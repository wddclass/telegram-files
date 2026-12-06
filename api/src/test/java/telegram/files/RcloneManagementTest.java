package telegram.files;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class RcloneManagementTest {

    @Test
    void validatesRemoteNamesProvidersAndPaths() {
        assertEquals("gdrive_1.main-2", RcloneConfigStore.validateRemoteName("  gdrive_1.main-2  "));
        assertThrows(IllegalArgumentException.class, () -> RcloneConfigStore.validateRemoteName("-bad"));
        assertThrows(IllegalArgumentException.class, () -> RcloneConfigStore.validateRemoteName("my:drive"));
        assertThrows(IllegalArgumentException.class, () -> RcloneConfigStore.validateRemoteName("bad/name"));
        assertThrows(IllegalArgumentException.class, () -> RcloneConfigStore.validateRemoteName(" "));

        assertEquals("onedrive", RcloneConfigStore.validateProviderType(" OneDrive "));
        assertThrows(IllegalArgumentException.class, () -> RcloneConfigStore.validateProviderType("drive;rm -rf"));

        assertEquals("", RcloneConfigStore.normalizeRelativePath(" / / "));
        assertEquals("Telegram/Videos", RcloneConfigStore.normalizeRelativePath("/Telegram\\Videos/"));
        assertThrows(IllegalArgumentException.class, () -> RcloneConfigStore.normalizeRelativePath("../secret"));

        assertEquals("New Folder", RcloneConfigStore.validateFolderName(" New Folder "));
        assertThrows(IllegalArgumentException.class, () -> RcloneConfigStore.validateFolderName("a/b"));
        assertThrows(IllegalArgumentException.class, () -> RcloneConfigStore.validateFolderName(".."));
    }

    @Test
    void extractsTokenFromPlainJsonAndAuthorizeOutput() {
        String plain = "{\"access_token\":\"abc\",\"refresh_token\":\"def\",\"expiry\":\"2099-01-01T00:00:00Z\"}";
        JsonObject parsed = new JsonObject(RcloneConfigStore.extractTokenJson(plain));
        assertEquals("abc", parsed.getString("access_token"));

        String cliOutput = """
                Paste the following into your remote machine --->
                {"access_token":"tok123","token_type":"Bearer","refresh_token":"ref456"}
                <---End paste
                """;
        JsonObject parsedCli = new JsonObject(RcloneConfigStore.extractTokenJson(cliOutput));
        assertEquals("tok123", parsedCli.getString("access_token"));
        assertEquals("ref456", parsedCli.getString("refresh_token"));

        // rclone authorize 带自定义 client_id/client_secret/scope 参数 blob 时输出无 padding 的 Base64 包装 JSON
        String wrappedJson = new JsonObject().put("token", plain).encode();
        String base64Blob = Base64.getEncoder().withoutPadding().encodeToString(wrappedJson.getBytes(StandardCharsets.UTF_8));
        String blobCliOutput = """
                2026/12/06 17:37:00 NOTICE: Waiting for code...
                2026/12/06 17:37:10 NOTICE: Got code
                Paste the following into your remote machine --->
                %s
                <---End paste
                """.formatted(base64Blob);
        JsonObject parsedBlob = new JsonObject(RcloneConfigStore.extractTokenJson(blobCliOutput));
        assertEquals("abc", parsedBlob.getString("access_token"));
        assertEquals("def", parsedBlob.getString("refresh_token"));

        // 直接粘贴裸 Base64 字符串也应正常解析
        JsonObject parsedRawBase64 = new JsonObject(RcloneConfigStore.extractTokenJson(base64Blob));
        assertEquals("abc", parsedRawBase64.getString("access_token"));

        assertThrows(IllegalArgumentException.class, () -> RcloneConfigStore.extractTokenJson("{}"));
        assertThrows(IllegalArgumentException.class, () -> RcloneConfigStore.extractTokenJson("not json"));
    }

    @Test
    void parsesCallbackQueriesSafelyWithoutSsrf() {
        assertEquals("code=abc123&state=xyz",
                RcloneAuthManager.extractCallbackQuery("http://127.0.0.1:53682/?code=abc123&state=xyz", "xyz"));
        assertEquals("code=abc123&state=xyz",
                RcloneAuthManager.extractCallbackQuery("http://localhost:53682/?code=abc123&state=xyz", "xyz"));
        assertEquals("code=abc123&state=xyz",
                RcloneAuthManager.extractCallbackQuery("?code=abc123&state=xyz", "xyz"));
        assertEquals("code=rawcode&state=expected-state",
                RcloneAuthManager.extractCallbackQuery("rawcode", "expected-state"));

        String googleCallback = "http://127.0.0.1:53682/?state=WpjoK08zoGXg9USzYeRGcg&iss=https://accounts.google.com&code=4/0AUn6Hd_test&scope=https://www.googleapis.com/auth/drive";
        String googleQuery = RcloneAuthManager.extractCallbackQuery(googleCallback, "WpjoK08zoGXg9USzYeRGcg");
        assertEquals("WpjoK08zoGXg9USzYeRGcg", RcloneAuthManager.extractQueryParam(googleQuery, "state"));
        assertEquals("4/0AUn6Hd_test", RcloneAuthManager.extractQueryParam(googleQuery, "code"));

        assertThrows(IllegalArgumentException.class,
                () -> RcloneAuthManager.extractCallbackQuery("http://127.0.0.1:53682/", "xyz"));
        assertThrows(IllegalArgumentException.class,
                () -> RcloneAuthManager.extractCallbackQuery("code=a\nb", "xyz"));
    }

    @Test
    void encodesAuthorizeBlobWithoutBase64Padding() {
        JsonObject cfg = new JsonObject()
                .put("client_id", "cid")
                .put("scope", "drive.file")
                .put("token", "should-not-be-included");
        String blob = RcloneAuthManager.encodeAuthBlob(cfg);
        assertNotNull(blob);
        assertFalse(blob.contains("="));
        List<String> cmd = RcloneAuthManager.buildAuthorizeCommand("drive", cfg);
        assertEquals(List.of("rclone", "authorize", "drive", blob, "--auth-no-open-browser"), cmd);

        assertNull(RcloneAuthManager.encodeAuthBlob(new JsonObject().put("type", "drive")));
    }

    @Test
    void removesOnlyTargetSectionKeysOnLogoutAndMergesIniSections() {
        String ini = """
                [gdrive]
                type = drive
                client_id = custom-id
                token = {"access_token":"secret"}

                [onedrive]
                type = onedrive
                token = {"access_token":"keep-me"}
                """;
        String afterLogout = RcloneConfigStore.removeIniKeys(ini, "gdrive", Set.of("token"));
        assertFalse(afterLogout.contains("\"secret\""));
        assertTrue(afterLogout.contains("client_id = custom-id"));
        assertTrue(afterLogout.contains("\"keep-me\""));

        String imported = """
                [gdrive]
                type = drive
                token = {"access_token":"new-tok"}

                [dropbox]
                type = dropbox
                token = {"access_token":"dbx"}
                """;
        String merged = RcloneConfigStore.mergeIniContent(afterLogout, imported);
        assertTrue(merged.contains("[gdrive]"));
        assertTrue(merged.contains("[onedrive]"));
        assertTrue(merged.contains("[dropbox]"));
        assertTrue(merged.contains("\"new-tok\""));
        assertTrue(merged.contains("\"keep-me\""));
    }

    @Test
    void summarizesRemotesWithoutExposingSecrets() {
        JsonObject loggedInDrive = new JsonObject()
                .put("type", "drive")
                .put("client_id", "my-id")
                .put("client_secret", "super-secret")
                .put("token", "{\"access_token\":\"a\",\"refresh_token\":\"r\",\"expiry\":\"2099-01-01T00:00:00Z\"}");
        JsonObject summary = RcloneConfigStore.summarizeRemote("gdrive", loggedInDrive);
        assertEquals("connected", summary.getString("status"));
        assertTrue(summary.getBoolean("loggedIn"));
        assertTrue(summary.getBoolean("hasRefreshToken"));
        assertTrue(summary.getBoolean("hasCustomClient"));
        assertFalse(summary.encode().contains("super-secret"));
        assertFalse(summary.encode().contains("refresh_token\":\"r"));

        JsonObject loggedOutDrive = new JsonObject()
                .put("type", "drive")
                .put("client_id", "my-id");
        JsonObject outSummary = RcloneConfigStore.summarizeRemote("gdrive", loggedOutDrive);
        assertEquals("logged_out", outSummary.getString("status"));
        assertFalse(outSummary.getBoolean("loggedIn"));

        JsonObject incompleteOneDrive = new JsonObject()
                .put("type", "onedrive")
                .put("token", "{\"access_token\":\"a\",\"refresh_token\":\"r\"}");
        JsonObject odSummary = RcloneConfigStore.summarizeRemote("od", incompleteOneDrive);
        assertEquals("needs_setup", odSummary.getString("status"));
        assertTrue(odSummary.getBoolean("needsSetup"));
    }

    @Test
    void managesLocalRemoteAndBrowsesDirectoriesEndToEnd(@TempDir Path tempDir) throws Exception {
        RcloneRunner.DetailedResult version = RcloneRunner.runSeparate(List.of("rclone", "version"), Duration.ofSeconds(5));
        Assumptions.assumeTrue(version.success(), "rclone binary is not installed in test environment");

        Path confPath = tempDir.resolve("nested/rclone.conf");
        Path storageRoot = tempDir.resolve("storage");
        Files.createDirectories(storageRoot.resolve("Alpha"));
        Files.createDirectories(storageRoot.resolve("Beta/Sub"));
        Files.writeString(storageRoot.resolve("ignored-file.txt"), "hello");

        // 创建本地 remote 并列出
        JsonObject created = RcloneConfigStore.saveRemote(confPath.toString(), "mybox", "local", Map.of(), false);
        assertEquals("mybox", created.getString("name"));
        assertEquals("local", created.getString("type"));
        assertTrue(Files.isRegularFile(confPath));

        // 浏览目录并创建新目录
        String rootRel = RcloneConfigStore.normalizeRelativePath(storageRoot.toString());
        JsonObject browse = RcloneConfigStore.browseDirectories(confPath.toString(), "mybox", "/" + rootRel);
        JsonArray dirs = browse.getJsonArray("directories");
        assertEquals(2, dirs.size());
        assertEquals("Alpha", dirs.getJsonObject(0).getString("name"));
        assertEquals("Beta", dirs.getJsonObject(1).getString("name"));

        RcloneConfigStore.createDirectory(confPath.toString(), "mybox", "/" + rootRel, "Gamma");
        assertTrue(Files.isDirectory(storageRoot.resolve("Gamma")));

        // 模拟 OAuth remote 登出后保留配置但变为 logged_out，然后删除
        RcloneConfigStore.importConfig(confPath.toString(), """
                [testdrive]
                type = drive
                client_id = cid-123
                token = {"access_token":"expired","refresh_token":"ref"}
                """, false);
        JsonObject logoutRes = RcloneConfigStore.logoutRemote(confPath.toString(), "testdrive");
        assertEquals("logged_out", logoutRes.getJsonObject("remote").getString("status"));
        assertFalse(logoutRes.getJsonObject("remote").getBoolean("loggedIn"));
        assertTrue(logoutRes.getJsonObject("remote").getBoolean("hasCustomClient"));

        RcloneConfigStore.deleteRemote(confPath.toString(), "testdrive");
        assertFalse(RcloneConfigStore.dumpConfig(confPath.toString()).containsKey("testdrive"));

        // 端到端测试带自定义 client_id/client_secret 的 OAuth remote 创建 -> Base64 包装 token 写入 -> 回答 teamdrive 问题 -> 落盘生效
        RcloneConfigStore.saveRemote(confPath.toString(), "mygdrive", "drive",
                Map.of("client_id", "my-cid", "client_secret", "my-csec"), false);
        String dummyToken = "{\"access_token\":\"tok-live\",\"token_type\":\"Bearer\",\"refresh_token\":\"ref-live\",\"expiry\":\"2099-01-01T00:00:00Z\"}";
        String wrappedDummy = java.util.Base64.getEncoder().withoutPadding().encodeToString(
                new JsonObject().put("token", dummyToken).encode().getBytes(StandardCharsets.UTF_8));
        JsonObject authStep = RcloneAuthManager.INSTANCE.applyTokenDirectly(confPath.toString(), "mygdrive", wrappedDummy);
        if ("needs_input".equals(authStep.getString("status"))) {
            authStep = RcloneAuthManager.INSTANCE.continueSession(authStep.getString("sessionId"), "false");
        }
        assertEquals("completed", authStep.getString("status"));
        JsonObject savedDrive = RcloneConfigStore.dumpConfig(confPath.toString()).getJsonObject("mygdrive");
        assertNotNull(savedDrive);
        assertEquals("drive", savedDrive.getString("type"));
        assertEquals("my-cid", savedDrive.getString("client_id"));
        assertTrue(savedDrive.getString("token", "").contains("tok-live"));

        // 特殊设备文件（如 /dev/null）应被明确拒绝，不再静默丢弃配置
        Path devNull = Path.of("/dev/null");
        if (Files.exists(devNull) && !Files.isRegularFile(devNull)) {
            assertThrows(IllegalStateException.class,
                    () -> RcloneConfigStore.ensureConfigWritable("/dev/null"));
            JsonObject devNullStatus = RcloneConfigStore.getStatus("/dev/null");
            assertNotNull(devNullStatus.getString("error"));
        }
    }
}
