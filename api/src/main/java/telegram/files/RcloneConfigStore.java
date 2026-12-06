package telegram.files;

import cn.hutool.core.util.StrUtil;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 封装 rclone 配置管理、网盘类型查询、登录态检测、登出/删除以及远程目录浏览能力。
 * 所有命令参数均以 argv 列表直接传给 ProcessBuilder，不经过 shell。
 */
public final class RcloneConfigStore {

    private static final Duration QUICK_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration BROWSE_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration DISCONNECT_TIMEOUT = Duration.ofSeconds(10);

    private static final Pattern VALID_REMOTE_NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");
    private static final Pattern VALID_PROVIDER_TYPE = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,47}$");
    private static final Pattern INI_SECTION_HEADER = Pattern.compile("^\\s*\\[([^\\]]+)]\\s*$");
    private static final Pattern INI_KEY_VALUE = Pattern.compile("^\\s*([A-Za-z0-9_.-]+)\\s*=.*$");

    /** 常见使用 OAuth2 授权流程的 rclone 后端类型 */
    public static final Set<String> OAUTH_TYPES = Set.of(
            "drive", "onedrive", "dropbox", "box", "pcloud", "yandex",
            "google photos", "googlephotos", "amazon cloud drive", "hidrive",
            "jottacloud", "mailru", "opendrive", "putio", "sharefile", "sugarsync", "zoho"
    );

    /** 登出时需要从本地配置文件中清除的敏感凭据键 */
    private static final Set<String> LOGOUT_KEYS_OAUTH = Set.of("token");
    private static final Set<String> LOGOUT_KEYS_CREDENTIALS = Set.of("pass", "password", "secret_access_key", "key_pem", "token");

    /** 脱敏摘要中允许返回给前端的非敏感展示字段 */
    private static final Set<String> SAFE_DISPLAY_KEYS = Set.of(
            "scope", "region", "endpoint", "url", "host", "port", "vendor",
            "provider", "user", "drive_type", "root_folder_id", "team_drive", "hostname"
    );

    private static final Object CONFIG_WRITE_LOCK = new Object();

    private static volatile List<JsonObject> cachedAllProviders;

    private RcloneConfigStore() {
    }

    public static String validateRemoteName(String name) {
        String trimmed = name == null ? "" : name.trim();
        if (!VALID_REMOTE_NAME.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid remote name: use letters, digits, '.', '_' or '-' and start with a letter or digit");
        }
        return trimmed;
    }

    public static String validateProviderType(String type) {
        String trimmed = type == null ? "" : type.trim().toLowerCase(Locale.ROOT);
        if (!VALID_PROVIDER_TYPE.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid provider type");
        }
        return trimmed;
    }

    public static String normalizeRelativePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return "";
        }
        String unified = rawPath.replace('\\', '/').trim();
        List<String> segments = new ArrayList<>();
        for (String segment : unified.split("/")) {
            String trimmed = segment.trim();
            if (trimmed.isEmpty() || ".".equals(trimmed)) {
                continue;
            }
            if ("..".equals(trimmed) || trimmed.indexOf('\0') >= 0 || trimmed.indexOf('\n') >= 0 || trimmed.indexOf('\r') >= 0) {
                throw new IllegalArgumentException("Invalid remote directory path");
            }
            segments.add(trimmed);
        }
        return String.join("/", segments);
    }

    public static String validateFolderName(String rawName) {
        String name = rawName == null ? "" : rawName.trim();
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)
                || name.contains("/") || name.contains("\\")
                || name.indexOf('\0') >= 0 || name.indexOf('\n') >= 0 || name.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("Invalid folder name");
        }
        return name;
    }

    public static boolean isOAuthType(String type) {
        return type != null && OAUTH_TYPES.contains(type.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * 获取 rclone 安装状态、版本、配置文件路径以及所有已配置网盘的脱敏摘要。
     */
    public static JsonObject getStatus(String configPath) {
        Path path = Path.of(configPath);
        boolean configExists = Files.isRegularFile(path);

        RcloneRunner.DetailedResult versionRes = RcloneRunner.runSeparate(List.of("rclone", "version"), QUICK_TIMEOUT, 4096);
        boolean available = versionRes.success();
        String version = "";
        if (available && StrUtil.isNotBlank(versionRes.stdout())) {
            String firstLine = versionRes.stdout().lines().findFirst().orElse("").trim();
            version = firstLine;
        }

        JsonArray remotes = new JsonArray();
        String error = null;
        if (Files.exists(path) && !configExists) {
            error = "Invalid rclone config path (not a regular file): " + configPath
                    + ". Please set it to a regular file path such as /app/data/rclone/rclone.conf.";
        } else if (available) {
            try {
                for (JsonObject item : listRemotes(configPath)) {
                    remotes.add(item);
                }
            } catch (RuntimeException e) {
                error = e.getMessage();
            }
        } else {
            error = StrUtil.blankToDefault(versionRes.stderr(), "rclone is not installed or not on PATH");
        }

        JsonObject result = new JsonObject()
                .put("available", available)
                .put("version", version)
                .put("configPath", configPath)
                .put("configExists", configExists)
                .put("remotes", remotes);
        if (error != null) {
            result.put("error", error);
        }
        return result;
    }

    /**
     * 读取 rclone.conf 原始 dump（仅限后端内部使用，不直接返回前端）。
     */
    public static JsonObject dumpConfig(String configPath) {
        Path path = Path.of(configPath);
        if (!Files.isRegularFile(path)) {
            return new JsonObject();
        }
        RcloneRunner.DetailedResult res = RcloneRunner.runSeparate(
                List.of("rclone", "config", "dump", "--config", configPath),
                QUICK_TIMEOUT,
                512 * 1024
        );
        if (!res.success()) {
            throw new IllegalStateException(StrUtil.blankToDefault(res.combinedOutput(), "Failed to read rclone config"));
        }
        String stdout = res.stdout();
        if (StrUtil.isBlank(stdout)) {
            return new JsonObject();
        }
        return new JsonObject(stdout);
    }

    /**
     * 列出已配置的全部网盘及其脱敏登录状态。
     */
    public static List<JsonObject> listRemotes(String configPath) {
        JsonObject dump = dumpConfig(configPath);
        List<JsonObject> items = new ArrayList<>();
        for (String name : dump.fieldNames()) {
            JsonObject raw = dump.getJsonObject(name);
            if (raw == null) {
                continue;
            }
            items.add(summarizeRemote(name, raw));
        }
        items.sort(Comparator.comparing(item -> item.getString("name", "").toLowerCase(Locale.ROOT)));
        return items;
    }

    /**
     * 将单个 remote 的配置转换为安全的脱敏摘要，绝不泄露 token / password / secret。
     */
    public static JsonObject summarizeRemote(String name, JsonObject raw) {
        String type = raw.getString("type", "").trim().toLowerCase(Locale.ROOT);
        boolean oauth = isOAuthType(type);
        String tokenStr = raw.getString("token", "");

        boolean loggedIn;
        boolean hasRefreshToken = false;
        boolean tokenExpired = false;
        String tokenExpiry = null;

        if (oauth) {
            TokenInfo info = inspectToken(tokenStr);
            loggedIn = info.present();
            hasRefreshToken = info.hasRefreshToken();
            tokenExpiry = info.expiry();
            tokenExpired = info.expired();
        } else if ("local".equals(type)) {
            loggedIn = true;
        } else if ("s3".equals(type)) {
            loggedIn = StrUtil.isNotBlank(raw.getString("access_key_id"))
                    || "true".equalsIgnoreCase(raw.getString("env_auth"));
        } else if ("webdav".equals(type) || "sftp".equals(type) || "ftp".equals(type) || "smb".equals(type)) {
            loggedIn = StrUtil.isNotBlank(raw.getString("url")) || StrUtil.isNotBlank(raw.getString("host"));
            boolean hasUser = StrUtil.isNotBlank(raw.getString("user"));
            boolean hasPass = StrUtil.isNotBlank(raw.getString("pass")) || StrUtil.isNotBlank(raw.getString("key_file")) || StrUtil.isNotBlank(raw.getString("key_pem"));
            if (hasUser && !hasPass && !"webdav".equals(type)) {
                loggedIn = false;
            }
        } else {
            loggedIn = !raw.isEmpty();
        }

        boolean needsSetup = "onedrive".equals(type) && loggedIn && StrUtil.isBlank(raw.getString("drive_id"));
        boolean hasCustomClient = StrUtil.isNotBlank(raw.getString("client_id"));

        JsonObject meta = new JsonObject();
        for (String key : SAFE_DISPLAY_KEYS) {
            String value = raw.getString(key);
            if (StrUtil.isNotBlank(value)) {
                meta.put(key, value);
            }
        }

        String status;
        if (!loggedIn) {
            status = "logged_out";
        } else if (needsSetup) {
            status = "needs_setup";
        } else if (oauth && tokenExpired && !hasRefreshToken) {
            status = "expired";
        } else {
            status = "connected";
        }

        JsonObject summary = new JsonObject()
                .put("name", name)
                .put("type", type)
                .put("oauth", oauth)
                .put("loggedIn", loggedIn)
                .put("status", status)
                .put("needsSetup", needsSetup)
                .put("hasRefreshToken", hasRefreshToken)
                .put("tokenExpired", tokenExpired)
                .put("hasCustomClient", hasCustomClient)
                .put("meta", meta);
        if (tokenExpiry != null) {
            summary.put("tokenExpiry", tokenExpiry);
        }
        return summary;
    }

    public record TokenInfo(boolean present, boolean hasRefreshToken, String expiry, boolean expired) {
    }

    public static TokenInfo inspectToken(String tokenStr) {
        if (StrUtil.isBlank(tokenStr)) {
            return new TokenInfo(false, false, null, false);
        }
        try {
            JsonObject obj = new JsonObject(tokenStr.trim());
            String accessToken = obj.getString("access_token");
            String refreshToken = obj.getString("refresh_token");
            boolean present = StrUtil.isNotBlank(accessToken) || StrUtil.isNotBlank(refreshToken);
            String expiry = obj.getString("expiry");
            boolean expired = false;
            if (StrUtil.isNotBlank(expiry)) {
                try {
                    Instant exp = OffsetDateTime.parse(expiry).toInstant();
                    expired = exp.isBefore(Instant.now());
                } catch (Exception ignored) {
                    // 忽略非标准时间格式
                }
            }
            return new TokenInfo(present, StrUtil.isNotBlank(refreshToken), expiry, expired);
        } catch (Exception e) {
            return new TokenInfo(false, false, null, false);
        }
    }

    /**
     * 从用户粘贴的文本（纯 JSON、rclone authorize 输出的明文 JSON 或 Base64 编码配置块）中提取合法的 token JSON。
     */
    public static String extractTokenJson(String rawInput) {
        if (rawInput == null || rawInput.isBlank()) {
            throw new IllegalArgumentException("Token is empty");
        }
        String text = rawInput.trim();
        int arrowStart = text.indexOf("--->");
        if (arrowStart >= 0) {
            int arrowEnd = text.indexOf("<---", arrowStart + 4);
            if (arrowEnd > arrowStart) {
                text = text.substring(arrowStart + 4, arrowEnd).trim();
            }
        }
        JsonObject parsed = parseTokenContainer(text);
        if (parsed == null) {
            throw new IllegalArgumentException("No JSON token found in input");
        }
        JsonObject tokenObj = unwrapTokenObject(parsed);
        if (tokenObj == null
                || (StrUtil.isBlank(tokenObj.getString("access_token"))
                && StrUtil.isBlank(tokenObj.getString("refresh_token")))) {
            throw new IllegalArgumentException("Token JSON must contain access_token or refresh_token");
        }
        return tokenObj.encode();
    }

    private static JsonObject parseTokenContainer(String text) {
        int firstBrace = text.indexOf('{');
        int lastBrace = text.lastIndexOf('}');
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            String candidate = text.substring(firstBrace, lastBrace + 1).trim();
            try {
                return new JsonObject(candidate);
            } catch (Exception e) {
                throw new IllegalArgumentException("Invalid token JSON format");
            }
        }
        // rclone authorize 带自定义参数 blob（如 client_id/client_secret/scope）时，
        // 会输出无 '=' padding 的 Base64 编码 JSON（通常形如 {"token":"{...}"}）
        String compact = text.replaceAll("\\s+", "");
        if (compact.length() < 8) {
            return null;
        }
        byte[] decoded = decodeBase64Flexible(compact);
        if (decoded == null) {
            return null;
        }
        String decodedText = new String(decoded, StandardCharsets.UTF_8).trim();
        int bFirst = decodedText.indexOf('{');
        int bLast = decodedText.lastIndexOf('}');
        if (bFirst < 0 || bLast <= bFirst) {
            return null;
        }
        try {
            return new JsonObject(decodedText.substring(bFirst, bLast + 1).trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] decodeBase64Flexible(String compact) {
        try {
            return Base64.getDecoder().decode(compact);
        } catch (IllegalArgumentException ignored) {
            try {
                return Base64.getUrlDecoder().decode(compact);
            } catch (IllegalArgumentException ignored2) {
                return null;
            }
        }
    }

    private static JsonObject unwrapTokenObject(JsonObject parsed) {
        if (StrUtil.isNotBlank(parsed.getString("access_token"))
                || StrUtil.isNotBlank(parsed.getString("refresh_token"))) {
            return parsed;
        }
        Object inner = parsed.getValue("token");
        if (inner instanceof JsonObject innerObj) {
            return innerObj;
        }
        if (inner instanceof String innerStr && StrUtil.isNotBlank(innerStr)) {
            try {
                return new JsonObject(innerStr.trim());
            } catch (Exception e) {
                throw new IllegalArgumentException("Invalid nested token JSON format");
            }
        }
        return parsed;
    }

    /**
     * 检查目标配置文件是否可写；对于单文件只读挂载 (:ro)、目录或特殊设备文件（如 /dev/null）立即返回明确错误。
     */
    public static void ensureConfigWritable(String configPath) {
        Path target = Path.of(configPath);
        if (Files.isDirectory(target)) {
            throw new IllegalStateException(
                    "rclone config path is a directory, not a file: " + configPath
                            + ". Please set it to a regular file path such as /app/data/rclone/rclone.conf.");
        }
        if (Files.exists(target)) {
            if (!Files.isRegularFile(target)) {
                throw new IllegalStateException(
                        "rclone config path is not a regular file (" + configPath
                                + "). Please set the Rclone config path in Settings to a regular file such as /app/data/rclone/rclone.conf.");
            }
            try (OutputStream ignored = Files.newOutputStream(target, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                // 仅通过内核态打开校验写权限，不写入任何字节
            } catch (IOException e) {
                throw new IllegalStateException(
                        "rclone config is not writable (" + configPath + "): " + e.getMessage()
                                + ". If mounted with :ro in Docker, please remove :ro or mount a writable directory.", e);
            }
            return;
        }
        ensureParentDirectory(configPath);
        try (OutputStream ignored = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            // 新建空配置文件验证父目录可写
        } catch (IOException e) {
            throw new IllegalStateException(
                    "Cannot create rclone config (" + configPath + "): " + e.getMessage(), e);
        }
    }

    /**
     * 在临时副本上执行 rclone config 修改命令，完成后原地覆写回目标 configPath。
     * 避免 Linux 禁止对 Docker 单文件 bind mount 执行 rename() 导致 rclone 静默保存失败。
     */
    public static <T> T withTempConfigWrite(String configPath, Function<Path, T> action) {
        synchronized (CONFIG_WRITE_LOCK) {
            ensureConfigWritable(configPath);
            Path target = Path.of(configPath);
            Path tempFile = null;
            try {
                tempFile = Files.createTempFile("tf-rclone-", ".conf");
                if (Files.isRegularFile(target)) {
                    String existing = Files.readString(target, StandardCharsets.UTF_8);
                    Files.writeString(tempFile, existing, StandardCharsets.UTF_8);
                }
                T result = action.apply(tempFile);
                String updated = Files.isRegularFile(tempFile)
                        ? Files.readString(tempFile, StandardCharsets.UTF_8)
                        : "";
                Files.writeString(target, updated, StandardCharsets.UTF_8);
                return result;
            } catch (IOException e) {
                throw new IllegalStateException(
                        "Failed to write rclone config (" + configPath + "): " + e.getMessage(), e);
            } finally {
                if (tempFile != null) {
                    try {
                        Files.deleteIfExists(tempFile);
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    /**
     * 创建或更新一个 remote 的基础参数。对非 OAuth 网盘会直接写入完整配置。
     */
    public static JsonObject saveRemote(String configPath, String remoteName, String type, Map<String, String> params, boolean updateExisting) {
        String validName = validateRemoteName(remoteName);
        String validType = validateProviderType(type);

        JsonObject existingDump = dumpConfig(configPath);
        boolean exists = existingDump.containsKey(validName);

        if (exists) {
            if (!updateExisting) {
                throw new IllegalArgumentException("Remote already exists: " + validName);
            }
            String existingType = existingDump.getJsonObject(validName).getString("type", "");
            if (!validType.equalsIgnoreCase(existingType)) {
                // 更改了网盘类型时先删除旧配置再重建，避免残留不兼容字段
                deleteRemote(configPath, validName);
                return saveRemote(configPath, validName, validType, params, false);
            }
        }

        withTempConfigWrite(configPath, tempPath -> {
            List<String> cmd = new ArrayList<>();
            cmd.add("rclone");
            cmd.add("config");
            if (exists) {
                cmd.add("update");
                cmd.add(validName);
            } else {
                cmd.add("create");
                cmd.add(validName);
                cmd.add(validType);
            }
            cmd.add("--config");
            cmd.add(tempPath.toString());
            cmd.add("--non-interactive");

            if (exists) {
                cmd.add("config_refresh_token=false");
            }

            if (params != null) {
                for (Map.Entry<String, String> entry : params.entrySet()) {
                    String key = entry.getKey() == null ? "" : entry.getKey().trim();
                    String value = entry.getValue();
                    if (key.isEmpty() || value == null) {
                        continue;
                    }
                    if (!key.matches("^[a-zA-Z0-9_]+$")) {
                        throw new IllegalArgumentException("Invalid option key: " + key);
                    }
                    if ("type".equalsIgnoreCase(key)) {
                        continue;
                    }
                    cmd.add(key + "=" + value);
                }
            }

            RcloneRunner.DetailedResult res = RcloneRunner.runSeparate(cmd, QUICK_TIMEOUT);
            if (!res.success() || (res.stderr() != null && res.stderr().contains("Failed to save config"))) {
                throw new IllegalStateException(StrUtil.blankToDefault(res.combinedOutput(), "Failed to save rclone remote"));
            }
            return null;
        });

        JsonObject updated = dumpConfig(configPath).getJsonObject(validName);
        if (updated == null || StrUtil.isBlank(updated.getString("type"))) {
            throw new IllegalStateException("Remote was not persisted with a valid type to rclone config: " + configPath);
        }
        return summarizeRemote(validName, updated);
    }

    /**
     * 登出指定网盘：先尝试远端吊销授权，再强制清除本地配置文件中的敏感登录凭据，但保留基础配置方便重新登录。
     */
    public static JsonObject logoutRemote(String configPath, String remoteName) {
        String validName = validateRemoteName(remoteName);
        JsonObject dump = dumpConfig(configPath);
        JsonObject remoteObj = dump.getJsonObject(validName);
        if (remoteObj == null) {
            throw new IllegalArgumentException("Remote not found: " + validName);
        }

        String type = remoteObj.getString("type", "").trim().toLowerCase(Locale.ROOT);
        boolean oauth = isOAuthType(type);
        boolean remoteRevoked = false;
        String revokeNote = null;

        if (oauth) {
            RcloneRunner.DetailedResult disconnectRes = RcloneRunner.runSeparate(
                    List.of("rclone", "config", "disconnect", validName + ":", "--config", configPath),
                    DISCONNECT_TIMEOUT
            );
            remoteRevoked = disconnectRes.success();
            if (!remoteRevoked && StrUtil.isNotBlank(disconnectRes.combinedOutput())) {
                revokeNote = disconnectRes.combinedOutput();
            }
        }

        // 无论远端 revoke 是否成功，强制清理本地敏感登录凭据，确保进入“已登出”状态
        Set<String> keysToRemove = oauth ? LOGOUT_KEYS_OAUTH : LOGOUT_KEYS_CREDENTIALS;
        removeKeysFromConfigFile(configPath, validName, keysToRemove);

        JsonObject after = dumpConfig(configPath).getJsonObject(validName);
        JsonObject summary = after == null
                ? new JsonObject().put("name", validName).put("type", type).put("loggedIn", false).put("status", "logged_out")
                : summarizeRemote(validName, after);
        JsonObject response = new JsonObject()
                .put("remote", summary)
                .put("remoteRevoked", remoteRevoked);
        if (revokeNote != null) {
            response.put("note", revokeNote);
        }
        return response;
    }

    /**
     * 彻底删除指定 remote 配置段。
     */
    public static void deleteRemote(String configPath, String remoteName) {
        String validName = validateRemoteName(remoteName);
        if (!Files.isRegularFile(Path.of(configPath))) {
            return;
        }
        withTempConfigWrite(configPath, tempPath -> {
            RcloneRunner.DetailedResult res = RcloneRunner.runSeparate(
                    List.of("rclone", "config", "delete", validName, "--config", tempPath.toString()),
                    QUICK_TIMEOUT
            );
            if (!res.success() || (res.stderr() != null && res.stderr().contains("Failed to save config"))) {
                throw new IllegalStateException(StrUtil.blankToDefault(res.combinedOutput(), "Failed to delete rclone remote"));
            }
            return null;
        });
    }

    /**
     * 测试网盘连通性，若后端支持 about 则同时返回空间容量信息。
     */
    public static JsonObject testRemote(String configPath, String remoteName) {
        String validName = validateRemoteName(remoteName);
        JsonObject dump = dumpConfig(configPath);
        if (!dump.containsKey(validName)) {
            throw new IllegalArgumentException("Remote not found: " + validName);
        }

        RcloneRunner.DetailedResult lsdRes = RcloneRunner.runSeparate(
                List.of("rclone", "lsd", validName + ":", "--max-depth", "1", "--config", configPath, "--contimeout", "10s", "--timeout", "15s", "--retries", "1"),
                Duration.ofSeconds(25)
        );
        if (!lsdRes.success()) {
            String message = StrUtil.blankToDefault(lsdRes.combinedOutput(), "Connection test failed");
            boolean authError = looksLikeAuthError(message);
            return new JsonObject()
                    .put("ok", false)
                    .put("authError", authError)
                    .put("error", message);
        }

        JsonObject result = new JsonObject().put("ok", true);
        RcloneRunner.DetailedResult aboutRes = RcloneRunner.runSeparate(
                List.of("rclone", "about", validName + ":", "--json", "--config", configPath, "--contimeout", "8s", "--timeout", "10s", "--retries", "1"),
                Duration.ofSeconds(12)
        );
        if (aboutRes.success() && StrUtil.isNotBlank(aboutRes.stdout())) {
            try {
                result.put("about", new JsonObject(aboutRes.stdout()));
            } catch (Exception ignored) {
                // 部分后端不支持 about JSON
            }
        }
        return result;
    }

    public static boolean looksLikeAuthError(String message) {
        if (StrUtil.isBlank(message)) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("invalid_grant")
                || lower.contains("unauthorized")
                || lower.contains("401")
                || lower.contains("invalid credentials")
                || lower.contains("token expired")
                || lower.contains("oauth")
                || lower.contains("didn't find section")
                || lower.contains("empty token")
                || lower.contains("reconnect");
    }

    /**
     * 浏览指定 remote 下某一目录的子目录列表。
     */
    public static JsonObject browseDirectories(String configPath, String remoteName, String relativePath) {
        String validName = validateRemoteName(remoteName);
        JsonObject remoteCfg = dumpConfig(configPath).getJsonObject(validName);
        boolean isLocal = remoteCfg != null && "local".equalsIgnoreCase(remoteCfg.getString("type", ""));
        String normalized = normalizeRelativePath(relativePath);
        boolean keepLeadingSlash = isLocal && (relativePath == null || relativePath.isBlank() || relativePath.trim().startsWith("/"));
        String displayPath = keepLeadingSlash ? (normalized.isEmpty() ? "/" : "/" + normalized) : normalized;
        String target = displayPath.isEmpty() ? validName + ":" : validName + ":" + displayPath;

        RcloneRunner.DetailedResult res = RcloneRunner.runSeparate(
                List.of(
                        "rclone", "lsjson", target,
                        "--dirs-only", "--no-modtime", "--no-mimetype",
                        "--config", configPath,
                        "--contimeout", "10s", "--timeout", "20s", "--retries", "1"
                ),
                BROWSE_TIMEOUT,
                1024 * 1024
        );
        if (!res.success()) {
            String message = StrUtil.blankToDefault(res.combinedOutput(), "Failed to browse remote directories");
            throw new IllegalStateException(message);
        }

        JsonArray directories = new JsonArray();
        if (StrUtil.isNotBlank(res.stdout())) {
            JsonArray rawList = new JsonArray(res.stdout());
            List<JsonObject> sorted = new ArrayList<>();
            for (int i = 0; i < rawList.size(); i++) {
                JsonObject item = rawList.getJsonObject(i);
                if (item == null || !item.getBoolean("IsDir", false)) {
                    continue;
                }
                String dirName = item.getString("Name", "");
                if (StrUtil.isBlank(dirName)) {
                    continue;
                }
                String fullPath;
                if (keepLeadingSlash) {
                    fullPath = "/".equals(displayPath) ? "/" + dirName : displayPath + "/" + dirName;
                } else {
                    fullPath = normalized.isEmpty() ? dirName : normalized + "/" + dirName;
                }
                sorted.add(new JsonObject()
                        .put("name", dirName)
                        .put("path", fullPath));
            }
            sorted.sort(Comparator.comparing(d -> d.getString("name", "").toLowerCase(Locale.ROOT)));
            for (JsonObject dir : sorted) {
                directories.add(dir);
            }
        }

        String parentPath = keepLeadingSlash ? "/" : "";
        int lastSlash = normalized.lastIndexOf('/');
        if (lastSlash > 0) {
            parentPath = (keepLeadingSlash ? "/" : "") + normalized.substring(0, lastSlash);
        }

        return new JsonObject()
                .put("remote", validName)
                .put("path", displayPath)
                .put("parentPath", parentPath)
                .put("fullRemote", displayPath.isEmpty() ? validName + ":" : validName + ":" + displayPath)
                .put("directories", directories);
    }

    /**
     * 在指定 remote 路径下创建新目录。
     */
    public static JsonObject createDirectory(String configPath, String remoteName, String parentPath, String folderName) {
        String validName = validateRemoteName(remoteName);
        JsonObject remoteCfg = dumpConfig(configPath).getJsonObject(validName);
        boolean isLocal = remoteCfg != null && "local".equalsIgnoreCase(remoteCfg.getString("type", ""));
        String normalizedParent = normalizeRelativePath(parentPath);
        boolean keepLeadingSlash = isLocal && parentPath != null && parentPath.trim().startsWith("/");
        String validFolder = validateFolderName(folderName);
        String fullPath;
        if (keepLeadingSlash) {
            fullPath = normalizedParent.isEmpty() ? "/" + validFolder : "/" + normalizedParent + "/" + validFolder;
        } else {
            fullPath = normalizedParent.isEmpty() ? validFolder : normalizedParent + "/" + validFolder;
        }
        String target = validName + ":" + fullPath;

        RcloneRunner.DetailedResult res = RcloneRunner.runSeparate(
                List.of("rclone", "mkdir", target, "--config", configPath, "--contimeout", "10s", "--timeout", "20s", "--retries", "1"),
                BROWSE_TIMEOUT
        );
        if (!res.success()) {
            throw new IllegalStateException(StrUtil.blankToDefault(res.combinedOutput(), "Failed to create remote directory"));
        }
        return new JsonObject()
                .put("name", validFolder)
                .put("path", fullPath)
                .put("fullRemote", target);
    }

    /**
     * 导入 rclone.conf 文本（支持合并或覆盖）。
     */
    public static List<JsonObject> importConfig(String configPath, String content, boolean replace) {
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("Config content is empty");
        }
        // 基本结构校验：至少包含一个 [section]
        boolean hasSection = false;
        for (String line : content.split("\\R")) {
            if (INI_SECTION_HEADER.matcher(line).matches()) {
                hasSection = true;
                break;
            }
        }
        if (!hasSection) {
            throw new IllegalArgumentException("Invalid rclone.conf: no [remote] section found");
        }

        synchronized (CONFIG_WRITE_LOCK) {
            ensureConfigWritable(configPath);
            Path targetPath = Path.of(configPath);
            String nextContent;
            try {
                if (!replace && Files.isRegularFile(targetPath)) {
                    String existing = Files.readString(targetPath, StandardCharsets.UTF_8);
                    nextContent = mergeIniContent(existing, content);
                } else {
                    nextContent = content.trim() + "\n";
                }
                Files.writeString(targetPath, nextContent, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalStateException("Failed to write rclone config: " + e.getMessage(), e);
            }
        }
        return listRemotes(configPath);
    }

    /**
     * 返回精选网盘列表 + rclone 动态支持的全部后端类型列表。
     */
    public static JsonObject listProviders() {
        JsonArray featured = new JsonArray();
        for (JsonObject p : featuredProviders()) {
            featured.add(p);
        }
        JsonArray all = new JsonArray();
        for (JsonObject p : loadAllRcloneProviders()) {
            all.add(p);
        }
        return new JsonObject()
                .put("featured", featured)
                .put("all", all);
    }

    private static List<JsonObject> featuredProviders() {
        return List.of(
                providerPreset("drive", "Google Drive", "oauth", true, List.of(
                        field("client_id", "Client ID", false, false, ""),
                        field("client_secret", "Client Secret", false, true, ""),
                        field("scope", "Scope", false, false, "drive"),
                        field("root_folder_id", "Root Folder ID", false, false, "")
                )),
                providerPreset("onedrive", "Microsoft OneDrive", "oauth", true, List.of(
                        field("client_id", "Client ID", false, false, ""),
                        field("client_secret", "Client Secret", false, true, ""),
                        field("region", "Region", false, false, "global")
                )),
                providerPreset("dropbox", "Dropbox", "oauth", true, List.of(
                        field("client_id", "App Key (Client ID)", false, false, ""),
                        field("client_secret", "App Secret (Client Secret)", false, true, "")
                )),
                providerPreset("box", "Box", "oauth", true, List.of(
                        field("client_id", "Client ID", false, false, ""),
                        field("client_secret", "Client Secret", false, true, "")
                )),
                providerPreset("pcloud", "pCloud", "oauth", true, List.of(
                        field("client_id", "Client ID", false, false, ""),
                        field("client_secret", "Client Secret", false, true, ""),
                        field("hostname", "Hostname", false, false, "api.pcloud.com")
                )),
                providerPreset("yandex", "Yandex Disk", "oauth", true, List.of(
                        field("client_id", "Client ID", false, false, ""),
                        field("client_secret", "Client Secret", false, true, "")
                )),
                providerPreset("webdav", "WebDAV / AList / OpenList", "protocol", false, List.of(
                        field("url", "URL", true, false, "https://example.com/dav"),
                        field("vendor", "Vendor", false, false, "other"),
                        field("user", "Username", false, false, ""),
                        field("pass", "Password", false, true, "")
                )),
                providerPreset("s3", "S3 / R2 / OSS / MinIO", "object", false, List.of(
                        field("provider", "Provider", false, false, "Other"),
                        field("access_key_id", "Access Key ID", true, false, ""),
                        field("secret_access_key", "Secret Access Key", true, true, ""),
                        field("region", "Region", false, false, ""),
                        field("endpoint", "Endpoint", false, false, "")
                )),
                providerPreset("sftp", "SFTP", "protocol", false, List.of(
                        field("host", "Host", true, false, ""),
                        field("port", "Port", false, false, "22"),
                        field("user", "Username", true, false, ""),
                        field("pass", "Password", false, true, "")
                )),
                providerPreset("ftp", "FTP", "protocol", false, List.of(
                        field("host", "Host", true, false, ""),
                        field("port", "Port", false, false, "21"),
                        field("user", "Username", false, false, ""),
                        field("pass", "Password", false, true, "")
                )),
                providerPreset("smb", "SMB / CIFS", "protocol", false, List.of(
                        field("host", "Host", true, false, ""),
                        field("port", "Port", false, false, "445"),
                        field("user", "Username", false, false, ""),
                        field("pass", "Password", false, true, "")
                )),
                providerPreset("local", "Local Filesystem", "local", false, List.of())
        );
    }

    private static JsonObject providerPreset(String type, String label, String category, boolean oauth, List<JsonObject> fields) {
        JsonArray arr = new JsonArray();
        fields.forEach(arr::add);
        return new JsonObject()
                .put("type", type)
                .put("label", label)
                .put("category", category)
                .put("oauth", oauth)
                .put("fields", arr);
    }

    private static JsonObject field(String name, String label, boolean required, boolean secret, String placeholder) {
        return new JsonObject()
                .put("name", name)
                .put("label", label)
                .put("required", required)
                .put("secret", secret)
                .put("placeholder", placeholder);
    }

    private static List<JsonObject> loadAllRcloneProviders() {
        List<JsonObject> cached = cachedAllProviders;
        if (cached != null) {
            return cached;
        }
        RcloneRunner.DetailedResult res = RcloneRunner.runSeparate(
                List.of("rclone", "config", "providers"),
                QUICK_TIMEOUT,
                4 * 1024 * 1024
        );
        if (!res.success() || StrUtil.isBlank(res.stdout())) {
            return List.of();
        }
        try {
            JsonArray raw = new JsonArray(res.stdout());
            List<JsonObject> parsed = new ArrayList<>();
            for (int i = 0; i < raw.size(); i++) {
                JsonObject p = raw.getJsonObject(i);
                if (p == null || p.getBoolean("Hide", false)) {
                    continue;
                }
                String name = p.getString("Name", "").trim();
                if (name.isEmpty()) {
                    continue;
                }
                String description = p.getString("Description", name);
                boolean oauth = isOAuthType(name);
                if (!oauth) {
                    JsonArray opts = p.getJsonArray("Options");
                    if (opts != null) {
                        for (int j = 0; j < opts.size(); j++) {
                            JsonObject opt = opts.getJsonObject(j);
                            if (opt != null && "token".equals(opt.getString("Name"))) {
                                oauth = true;
                                break;
                            }
                        }
                    }
                }
                parsed.add(new JsonObject()
                        .put("type", name)
                        .put("label", description)
                        .put("oauth", oauth));
            }
            parsed.sort(Comparator.comparing(item -> item.getString("type", "")));
            cachedAllProviders = List.copyOf(parsed);
            return cachedAllProviders;
        } catch (Exception e) {
            return List.of();
        }
    }

    static void ensureParentDirectory(String configPath) {
        Path path = Path.of(configPath);
        Path parent = path.getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (IOException e) {
                throw new IllegalStateException("Failed to create rclone config directory: " + e.getMessage(), e);
            }
        }
    }

    static void removeKeysFromConfigFile(String configPath, String sectionName, Set<String> keysToRemove) {
        synchronized (CONFIG_WRITE_LOCK) {
            Path path = Path.of(configPath);
            if (!Files.isRegularFile(path)) {
                return;
            }
            ensureConfigWritable(configPath);
            try {
                String original = Files.readString(path, StandardCharsets.UTF_8);
                String updated = removeIniKeys(original, sectionName, keysToRemove);
                Files.writeString(path, updated, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalStateException("Failed to update rclone config: " + e.getMessage(), e);
            }
        }
    }

    /**
     * 从 INI 文本的指定 section 中删除目标键，保留其余字段与注释。
     */
    public static String removeIniKeys(String iniContent, String sectionName, Set<String> keysToRemove) {
        if (iniContent == null || iniContent.isEmpty() || keysToRemove == null || keysToRemove.isEmpty()) {
            return iniContent == null ? "" : iniContent;
        }
        Set<String> lowerKeys = new LinkedHashSet<>();
        for (String key : keysToRemove) {
            lowerKeys.add(key.toLowerCase(Locale.ROOT));
        }

        StringBuilder out = new StringBuilder();
        String currentSection = null;
        String[] lines = iniContent.split("\\R", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            Matcher sectionMatcher = INI_SECTION_HEADER.matcher(line);
            if (sectionMatcher.matches()) {
                currentSection = sectionMatcher.group(1).trim();
                out.append(line);
                if (i < lines.length - 1) {
                    out.append('\n');
                }
                continue;
            }
            if (sectionName.equals(currentSection)) {
                Matcher kvMatcher = INI_KEY_VALUE.matcher(line);
                if (kvMatcher.matches() && lowerKeys.contains(kvMatcher.group(1).trim().toLowerCase(Locale.ROOT))) {
                    continue;
                }
            }
            out.append(line);
            if (i < lines.length - 1) {
                out.append('\n');
            }
        }
        return out.toString();
    }

    /**
     * 按 section 合并两份 INI 配置，后导入的同名 section 覆盖原有 section。
     */
    public static String mergeIniContent(String existing, String incoming) {
        Map<String, List<String>> sections = parseIniSections(existing);
        Map<String, List<String>> incomingSections = parseIniSections(incoming);
        sections.putAll(incomingSections);

        StringBuilder out = new StringBuilder();
        boolean first = true;
        for (Map.Entry<String, List<String>> entry : sections.entrySet()) {
            if (!first) {
                out.append('\n');
            }
            first = false;
            if (!entry.getKey().isEmpty()) {
                out.append('[').append(entry.getKey()).append("]\n");
            }
            for (String line : entry.getValue()) {
                out.append(line).append('\n');
            }
        }
        return out.toString();
    }

    private static Map<String, List<String>> parseIniSections(String content) {
        Map<String, List<String>> sections = new LinkedHashMap<>();
        if (content == null || content.isBlank()) {
            return sections;
        }
        String currentSection = "";
        List<String> currentLines = new ArrayList<>();
        for (String line : content.split("\\R")) {
            Matcher matcher = INI_SECTION_HEADER.matcher(line);
            if (matcher.matches()) {
                if (!currentSection.isEmpty() || !currentLines.isEmpty()) {
                    sections.put(currentSection, trimTrailingBlankLines(currentLines));
                }
                currentSection = matcher.group(1).trim();
                currentLines = new ArrayList<>();
            } else {
                currentLines.add(line);
            }
        }
        if (!currentSection.isEmpty() || !currentLines.isEmpty()) {
            sections.put(currentSection, trimTrailingBlankLines(currentLines));
        }
        return sections;
    }

    private static List<String> trimTrailingBlankLines(List<String> lines) {
        List<String> copy = new ArrayList<>(lines);
        while (!copy.isEmpty() && copy.getLast().isBlank()) {
            copy.removeLast();
        }
        return copy;
    }
}
