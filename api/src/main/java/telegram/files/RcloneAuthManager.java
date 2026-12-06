package telegram.files;

import cn.hutool.core.util.StrUtil;
import cn.hutool.log.Log;
import cn.hutool.log.LogFactory;
import io.vertx.core.json.JsonObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 管理 rclone OAuth 在线登录与重新登录会话。
 * 通过受控的本地 rclone authorize 进程 + 非交互 config update 状态机，
 * 支持本机浏览器自动回调、远程 Docker/NAS 粘贴回调链接转发以及直接粘贴 Token JSON。
 */
public final class RcloneAuthManager {

    private static final Log log = LogFactory.get();
    private static final Duration SESSION_TTL = Duration.ofMinutes(15);
    private static final Duration CONFIG_STEP_TIMEOUT = Duration.ofSeconds(30);
    private static final Pattern LOCAL_AUTH_URL = Pattern.compile("http://127\\.0\\.0\\.1:(\\d+)/auth\\?state=([^\\s\"']+)");
    private static final Set<String> AUTH_BLOB_KEYS = Set.of("client_id", "client_secret", "scope", "region", "hostname");

    public static final RcloneAuthManager INSTANCE = new RcloneAuthManager();

    private final Map<String, AuthSession> sessions = new ConcurrentHashMap<>();
    private final HttpClient localHttpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private volatile AuthSession activeProcessSession;

    private RcloneAuthManager() {
    }

    /**
     * 启动新的 OAuth 登录 / 重新登录会话。
     */
    public synchronized JsonObject startSession(String configPath, String remoteName, String requestedType, Map<String, String> params) {
        cleanupExpiredSessions();

        String validName = RcloneConfigStore.validateRemoteName(remoteName);
        // 在启动 OAuth 前提前校验配置文件可写性，避免授权完成后才因权限或挂载问题写盘失败
        RcloneConfigStore.ensureConfigWritable(configPath);
        JsonObject dump = RcloneConfigStore.dumpConfig(configPath);
        JsonObject existing = dump.getJsonObject(validName);

        String type;
        if (StrUtil.isNotBlank(requestedType)) {
            type = RcloneConfigStore.validateProviderType(requestedType);
        } else if (existing != null && StrUtil.isNotBlank(existing.getString("type"))) {
            type = RcloneConfigStore.validateProviderType(existing.getString("type"));
        } else {
            throw new IllegalArgumentException("Provider type is required for a new remote");
        }

        // 先确保 remote 基础段已存在（并写入可选的 client_id/client_secret/scope/region 等参数）
        Map<String, String> mergedParams = new LinkedHashMap<>();
        if (params != null) {
            for (Map.Entry<String, String> entry : params.entrySet()) {
                if (StrUtil.isNotBlank(entry.getKey()) && StrUtil.isNotBlank(entry.getValue())) {
                    mergedParams.put(entry.getKey().trim(), entry.getValue().trim());
                }
            }
        }
        if (existing == null) {
            RcloneConfigStore.saveRemote(configPath, validName, type, mergedParams, false);
        } else if (!mergedParams.isEmpty() || !type.equalsIgnoreCase(existing.getString("type", ""))) {
            RcloneConfigStore.saveRemote(configPath, validName, type, mergedParams, true);
        }

        // 重新读取合并后的配置，确保重新登录时能自动沿用之前保存的 client_id / client_secret / scope / region
        JsonObject currentConfig = RcloneConfigStore.dumpConfig(configPath).getJsonObject(validName);
        if (currentConfig == null) {
            currentConfig = new JsonObject().put("type", type);
        }

        // 停止上一个仍在占用 53682 端口的授权进程
        stopActiveProcess();

        String sessionId = UUID.randomUUID().toString();
        AuthSession session = new AuthSession(sessionId, configPath, validName, type);
        sessions.put(sessionId, session);
        activeProcessSession = session;

        List<String> command = buildAuthorizeCommand(type, currentConfig, configPath);
        session.commandHint = buildManualCommandHint(type, currentConfig);

        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            Process process = pb.start();
            session.process = process;
            Thread.startVirtualThread(() -> watchAuthorizeProcess(session, process));

            // 最多等待 4 秒捕获本地跳转链接并解析出真正的第三方 OAuth URL
            long deadline = System.currentTimeMillis() + 4000;
            while (System.currentTimeMillis() < deadline
                    && "starting".equals(session.status)
                    && process.isAlive()) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } catch (IOException e) {
            session.status = "failed";
            session.error = "Failed to start rclone authorize: " + e.getMessage();
        }

        return session.toJson();
    }

    /**
     * 查询会话当前状态。
     */
    public JsonObject getSession(String sessionId) {
        cleanupExpiredSessions();
        AuthSession session = requireSession(sessionId);
        return session.toJson();
    }

    /**
     * 远程部署场景：接收用户从浏览器地址栏复制的回调 URL（或 query / code），
     * 严格提取 query 后由服务端本地回放给 127.0.0.1:<localPort> 完成换取 token。
     */
    public JsonObject submitCallback(String sessionId, String rawCallback) {
        AuthSession session = requireSession(sessionId);
        if (!"waiting_auth".equals(session.status)) {
            if ("completed".equals(session.status) || "needs_input".equals(session.status)) {
                return session.toJson();
            }
            throw new IllegalStateException("Auth session is not waiting for callback (current status: " + session.status + ")");
        }
        if (session.localPort <= 0) {
            throw new IllegalStateException("Local rclone authorize listener is not ready yet");
        }

        String sanitizedQuery = extractCallbackQuery(rawCallback, session.expectedState);
        String callbackState = extractQueryParam(sanitizedQuery, "state");
        if (StrUtil.isNotBlank(session.expectedState)
                && StrUtil.isNotBlank(callbackState)
                && !session.expectedState.equals(callbackState)) {
            throw new IllegalArgumentException(
                    "OAuth state mismatch (this callback belongs to an older authorization link). "
                            + "Please click the current authorization link above and paste its new callback URL.");
        }
        URI localCallbackUri = URI.create("http://127.0.0.1:" + session.localPort + "/?" + sanitizedQuery);

        try {
            HttpRequest req = HttpRequest.newBuilder(localCallbackUri)
                    .timeout(Duration.ofSeconds(20))
                    .GET()
                    .build();
            HttpResponse<String> resp = localHttpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 400) {
                throw new IllegalStateException("rclone rejected OAuth callback (HTTP " + resp.statusCode() + "): "
                        + StrUtil.maxLength(StrUtil.blankToDefault(resp.body(), ""), 240));
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to deliver callback to local rclone authorize: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while submitting OAuth callback");
        }

        // 等待后台进程输出 token 并推进后续配置
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline && "waiting_auth".equals(session.status)) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        return session.toJson();
    }

    /**
     * 在当前会话中直接提交用户通过命令行获取的 Token JSON。
     */
    public JsonObject submitTokenToSession(String sessionId, String rawToken) {
        AuthSession session = requireSession(sessionId);
        String tokenJson = RcloneConfigStore.extractTokenJson(rawToken);
        session.destroyProcess();
        applyTokenAndAdvance(session, tokenJson);
        return session.toJson();
    }

    /**
     * 无需提前启动 OAuth 会话，直接用粘贴的 Token JSON 为指定 remote 登录/重新登录。
     */
    public JsonObject applyTokenDirectly(String configPath, String remoteName, String rawToken) {
        cleanupExpiredSessions();
        String validName = RcloneConfigStore.validateRemoteName(remoteName);
        JsonObject existing = RcloneConfigStore.dumpConfig(configPath).getJsonObject(validName);
        if (existing == null) {
            throw new IllegalArgumentException("Remote not found: " + validName);
        }
        String type = existing.getString("type", "");
        String tokenJson = RcloneConfigStore.extractTokenJson(rawToken);

        String sessionId = UUID.randomUUID().toString();
        AuthSession session = new AuthSession(sessionId, configPath, validName, type);
        sessions.put(sessionId, session);
        applyTokenAndAdvance(session, tokenJson);
        return session.toJson();
    }

    /**
     * 回答 rclone --non-interactive 后续配置问题（例如 OneDrive 选择 Drive 类型/ID、Google Drive 选择 Team Drive）。
     */
    public JsonObject continueSession(String sessionId, String answer) {
        AuthSession session = requireSession(sessionId);
        if (!"needs_input".equals(session.status) || StrUtil.isBlank(session.pendingState)) {
            throw new IllegalStateException("Auth session does not require further input");
        }
        String resultValue = answer == null ? "" : answer;
        JsonObject step = runConfigContinue(session.configPath, session.remoteName, session.pendingState, resultValue);
        handleConfigStepResponse(session, step);
        return session.toJson();
    }

    /**
     * 取消授权会话并释放端口。
     */
    public JsonObject cancelSession(String sessionId) {
        AuthSession session = sessions.get(sessionId);
        if (session == null) {
            return new JsonObject().put("sessionId", sessionId).put("status", "cancelled");
        }
        session.status = "cancelled";
        session.destroyProcess();
        if (activeProcessSession == session) {
            activeProcessSession = null;
        }
        return session.toJson();
    }

    /**
     * 停机时清理全部授权子进程。
     */
    public synchronized void closeAll() {
        for (AuthSession session : sessions.values()) {
            session.destroyProcess();
        }
        sessions.clear();
        activeProcessSession = null;
    }

    /**
     * 从用户粘贴的回调 URL / query / code 中安全提取用于本地回放的 query 字符串。
     * 仅提取查询参数，绝不返回任意 host 或路径，彻底杜绝 SSRF。
     */
    public static String extractCallbackQuery(String rawInput, String expectedState) {
        if (rawInput == null || rawInput.isBlank()) {
            throw new IllegalArgumentException("Callback URL is empty");
        }
        String trimmed = rawInput.trim();
        String query;
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            URI uri;
            try {
                uri = URI.create(trimmed);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Invalid callback URL");
            }
            query = uri.getRawQuery();
            if (StrUtil.isBlank(query)) {
                throw new IllegalArgumentException("Callback URL is missing query parameters (code & state)");
            }
        } else if (trimmed.startsWith("?")) {
            query = trimmed.substring(1);
        } else if (trimmed.contains("code=") || trimmed.contains("error=")) {
            query = trimmed;
        } else {
            // 容错：用户仅粘贴了 code 值本身
            if (StrUtil.isBlank(expectedState)) {
                throw new IllegalArgumentException("Please paste the full callback URL from your browser address bar");
            }
            query = "code=" + URLEncoder.encode(trimmed, StandardCharsets.UTF_8)
                    + "&state=" + URLEncoder.encode(expectedState, StandardCharsets.UTF_8);
        }

        if (query.indexOf('\r') >= 0 || query.indexOf('\n') >= 0 || query.indexOf(' ') >= 0) {
            throw new IllegalArgumentException("Invalid characters in callback query");
        }
        return query;
    }

    public static String extractQueryParam(String rawQuery, String paramName) {
        if (StrUtil.isBlank(rawQuery) || StrUtil.isBlank(paramName)) {
            return null;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            if (paramName.equals(key)) {
                return eq >= 0 ? pair.substring(eq + 1) : "";
            }
        }
        return null;
    }

    static List<String> buildAuthorizeCommand(String type, JsonObject remoteConfig) {
        return buildAuthorizeCommand(type, remoteConfig, null);
    }

    static List<String> buildAuthorizeCommand(String type, JsonObject remoteConfig, String configPath) {
        List<String> cmd = new ArrayList<>();
        cmd.add("rclone");
        cmd.add("authorize");
        cmd.add(type);
        String blob = encodeAuthBlob(remoteConfig);
        if (blob != null) {
            cmd.add(blob);
        }
        if (StrUtil.isNotBlank(configPath)) {
            cmd.add("--config");
            cmd.add(configPath);
        }
        cmd.add("--auth-no-open-browser");
        return cmd;
    }

    static String encodeAuthBlob(JsonObject remoteConfig) {
        if (remoteConfig == null) {
            return null;
        }
        JsonObject blobObj = new JsonObject();
        for (String key : AUTH_BLOB_KEYS) {
            String val = remoteConfig.getString(key);
            if (StrUtil.isNotBlank(val)) {
                blobObj.put(key, val.trim());
            }
        }
        if (blobObj.isEmpty()) {
            return null;
        }
        // rclone 使用不带 '=' padding 的 RawStdEncoding
        return Base64.getEncoder().withoutPadding().encodeToString(blobObj.encode().getBytes(StandardCharsets.UTF_8));
    }

    private static String buildManualCommandHint(String type, JsonObject remoteConfig) {
        String blob = encodeAuthBlob(remoteConfig);
        if (blob != null) {
            return "rclone authorize \"" + type + "\" \"" + blob + "\"";
        }
        return "rclone authorize \"" + type + "\"";
    }

    private void watchAuthorizeProcess(AuthSession session, Process process) {
        StringBuilder fullOutput = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (fullOutput.length() < 16384) {
                    fullOutput.append(line).append('\n');
                }
                if (session.localAuthUrl == null) {
                    Matcher matcher = LOCAL_AUTH_URL.matcher(line);
                    if (matcher.find()) {
                        session.localAuthUrl = matcher.group(0);
                        session.localPort = Integer.parseInt(matcher.group(1));
                        session.expectedState = matcher.group(2);
                        resolveExternalAuthUrl(session);
                    }
                }
            }
            boolean exited = process.waitFor(5, TimeUnit.SECONDS);
            if ("cancelled".equals(session.status) || "completed".equals(session.status) || "needs_input".equals(session.status)) {
                return;
            }
            String captured = fullOutput.toString();
            if (exited && process.exitValue() == 0) {
                try {
                    String tokenJson = RcloneConfigStore.extractTokenJson(captured);
                    applyTokenAndAdvance(session, tokenJson);
                } catch (RuntimeException e) {
                    session.status = "failed";
                    session.error = e.getMessage();
                }
            } else {
                session.status = "failed";
                session.error = StrUtil.maxLength(StrUtil.blankToDefault(captured.trim(), "rclone authorize failed"), 600);
            }
        } catch (Exception e) {
            if (!"cancelled".equals(session.status) && !"completed".equals(session.status) && !"needs_input".equals(session.status)) {
                session.status = "failed";
                session.error = e.getMessage();
            }
        } finally {
            session.destroyProcess();
            if (activeProcessSession == session) {
                activeProcessSession = null;
            }
        }
    }

    private void resolveExternalAuthUrl(AuthSession session) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(session.localAuthUrl))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<Void> resp = localHttpClient.send(req, HttpResponse.BodyHandlers.discarding());
            String location = resp.headers().firstValue("Location").orElse(null);
            if (StrUtil.isNotBlank(location)) {
                session.authUrl = location;
            } else {
                session.authUrl = session.localAuthUrl;
            }
            if ("starting".equals(session.status)) {
                session.status = "waiting_auth";
            }
        } catch (Exception e) {
            log.warn("Failed to resolve external OAuth redirect URL: %s".formatted(e.getMessage()));
            session.authUrl = session.localAuthUrl;
            if ("starting".equals(session.status)) {
                session.status = "waiting_auth";
            }
        }
    }

    /**
     * 将获取到的 OAuth token 写入 rclone.conf 并通过 --non-interactive 推进后续必要配置（如 OneDrive 选 Drive）。
     */
    private void applyTokenAndAdvance(AuthSession session, String tokenJson) {
        try {
            // 确保配置段存在且可写（即使此前未落盘也能补建）
            JsonObject current = RcloneConfigStore.dumpConfig(session.configPath).getJsonObject(session.remoteName);
            if (current == null || StrUtil.isBlank(current.getString("type"))) {
                RcloneConfigStore.saveRemote(session.configPath, session.remoteName, session.type, Map.of(), current != null);
            }

            // 在临时配置副本上一次性完成 OAuth 状态机推进，再原地写回真实 configPath（兼容单文件 bind mount）
            JsonObject nextStep = RcloneConfigStore.withTempConfigWrite(session.configPath, tempPath -> {
                RcloneRunner.DetailedResult initRes = RcloneRunner.runSeparate(
                        List.of("rclone", "config", "update", session.remoteName,
                                "config_refresh_token=true",
                                "--config", tempPath.toString(),
                                "--non-interactive"),
                        CONFIG_STEP_TIMEOUT
                );

                if (!initRes.success()) {
                    writeTokenOnTemp(tempPath, session.remoteName, tokenJson);
                    return new JsonObject().put("State", "");
                }

                JsonObject step = parseStepJson(initRes.stdout());
                if (step == null || StrUtil.isBlank(step.getString("State"))) {
                    writeTokenOnTemp(tempPath, session.remoteName, tokenJson);
                    return new JsonObject().put("State", "");
                }

                // 最多自动推进 4 步内置 OAuth 问答（config_is_local -> config_token）
                for (int guard = 0; guard < 4; guard++) {
                    String state = step.getString("State", "");
                    if (StrUtil.isBlank(state)) {
                        return new JsonObject().put("State", "");
                    }
                    JsonObject option = step.getJsonObject("Option");
                    String optionName = option == null ? "" : option.getString("Name", "");

                    if ("config_is_local".equals(optionName) || state.startsWith("*oauth-islocal")) {
                        step = runConfigContinueOnPath(tempPath.toString(), session.remoteName, state, "false");
                        continue;
                    }
                    if ("config_token".equals(optionName) || state.startsWith("*oauth-authorize")) {
                        step = runConfigContinueOnPath(tempPath.toString(), session.remoteName, state, tokenJson);
                        continue;
                    }
                    return step;
                }
                return step;
            });

            handleConfigStepResponse(session, nextStep);
        } catch (RuntimeException e) {
            session.status = "failed";
            session.error = e.getMessage();
        }
    }

    private void writeTokenOnTemp(java.nio.file.Path tempPath, String remoteName, String tokenJson) {
        RcloneRunner.DetailedResult res = RcloneRunner.runSeparate(
                List.of("rclone", "config", "update", remoteName,
                        "token=" + tokenJson,
                        "config_refresh_token=false",
                        "--config", tempPath.toString(),
                        "--non-interactive"),
                CONFIG_STEP_TIMEOUT
        );
        if (!res.success() || (res.stderr() != null && res.stderr().contains("Failed to save config"))) {
            throw new IllegalStateException(StrUtil.blankToDefault(res.combinedOutput(), "Failed to save OAuth token"));
        }
    }

    private JsonObject runConfigContinue(String configPath, String remoteName, String state, String result) {
        return RcloneConfigStore.withTempConfigWrite(configPath, tempPath ->
                runConfigContinueOnPath(tempPath.toString(), remoteName, state, result));
    }

    private JsonObject runConfigContinueOnPath(String configPath, String remoteName, String state, String result) {
        RcloneRunner.DetailedResult res = RcloneRunner.runSeparate(
                List.of("rclone", "config", "update", remoteName,
                        "--config", configPath,
                        "--non-interactive",
                        "--continue",
                        "--state", state,
                        "--result", result),
                CONFIG_STEP_TIMEOUT
        );
        if (!res.success() || (res.stderr() != null && res.stderr().contains("Failed to save config"))) {
            throw new IllegalStateException(StrUtil.blankToDefault(res.combinedOutput(), "rclone config update failed"));
        }
        JsonObject parsed = parseStepJson(res.stdout());
        return parsed == null ? new JsonObject().put("State", "") : parsed;
    }

    private void handleConfigStepResponse(AuthSession session, JsonObject step) {
        String state = step == null ? "" : step.getString("State", "");
        if (StrUtil.isBlank(state)) {
            finishSession(session);
            return;
        }
        session.pendingState = state;
        session.question = step.getJsonObject("Option");
        session.stepError = step.getString("Error", "");
        session.status = "needs_input";
    }

    private void finishSession(AuthSession session) {
        session.pendingState = null;
        session.question = null;
        session.stepError = null;
        session.status = "completed";
        JsonObject updated = RcloneConfigStore.dumpConfig(session.configPath).getJsonObject(session.remoteName);
        if (updated != null) {
            session.remoteSummary = RcloneConfigStore.summarizeRemote(session.remoteName, updated);
        }
    }

    private static JsonObject parseStepJson(String stdout) {
        if (StrUtil.isBlank(stdout)) {
            return null;
        }
        int start = stdout.indexOf('{');
        int end = stdout.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            return new JsonObject(stdout.substring(start, end + 1));
        } catch (Exception e) {
            return null;
        }
    }

    private void stopActiveProcess() {
        AuthSession prev = activeProcessSession;
        if (prev != null) {
            if ("starting".equals(prev.status) || "waiting_auth".equals(prev.status)) {
                prev.status = "cancelled";
            }
            prev.destroyProcess();
            activeProcessSession = null;
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private AuthSession requireSession(String sessionId) {
        AuthSession session = sessions.get(sessionId);
        if (session == null) {
            throw new IllegalArgumentException("Auth session not found or expired");
        }
        return session;
    }

    private void cleanupExpiredSessions() {
        long now = System.currentTimeMillis();
        sessions.entrySet().removeIf(entry -> {
            AuthSession s = entry.getValue();
            if (now - s.createdAtMs > SESSION_TTL.toMillis()) {
                s.destroyProcess();
                if (activeProcessSession == s) {
                    activeProcessSession = null;
                }
                return true;
            }
            return false;
        });
    }

    private static final class AuthSession {
        final String id;
        final String configPath;
        final String remoteName;
        final String type;
        final long createdAtMs = System.currentTimeMillis();

        volatile String status = "starting";
        volatile String authUrl;
        volatile String localAuthUrl;
        volatile int localPort;
        volatile String expectedState;
        volatile String commandHint;
        volatile String error;
        volatile String pendingState;
        volatile JsonObject question;
        volatile String stepError;
        volatile JsonObject remoteSummary;
        volatile Process process;

        AuthSession(String id, String configPath, String remoteName, String type) {
            this.id = id;
            this.configPath = configPath;
            this.remoteName = remoteName;
            this.type = type;
        }

        void destroyProcess() {
            Process p = this.process;
            if (p != null) {
                this.process = null;
                try {
                    if (p.isAlive()) {
                        p.destroy();
                        if (!p.waitFor(500, TimeUnit.MILLISECONDS)) {
                            p.destroyForcibly();
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    p.destroyForcibly();
                } catch (Exception ignored) {
                }
            }
        }

        JsonObject toJson() {
            JsonObject json = new JsonObject()
                    .put("sessionId", id)
                    .put("remoteName", remoteName)
                    .put("type", type)
                    .put("status", status)
                    .put("callbackPrefix", localPort > 0 ? "http://127.0.0.1:" + localPort + "/" : "http://127.0.0.1:53682/");
            if (authUrl != null) {
                json.put("authUrl", authUrl);
            }
            if (commandHint != null) {
                json.put("commandHint", commandHint);
            }
            if (StrUtil.isNotBlank(error)) {
                json.put("error", error);
            }
            if (question != null) {
                json.put("question", question);
            }
            if (StrUtil.isNotBlank(stepError)) {
                json.put("stepError", stepError);
            }
            if (remoteSummary != null) {
                json.put("remote", remoteSummary);
            }
            return json;
        }
    }
}
