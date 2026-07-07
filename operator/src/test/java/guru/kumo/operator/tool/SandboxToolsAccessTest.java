package guru.kumo.operator.tool;

import guru.kumo.operator.util.EnvFileLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SandboxToolsAccessTest {

    @TempDir
    Path tempDir;

    private String originalUserHome;
    private String originalUserDir;

    @BeforeEach
    void setUp() {
        originalUserHome = System.getProperty("user.home");
        originalUserDir = System.getProperty("user.dir");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (originalUserHome != null) {
            System.setProperty("user.home", originalUserHome);
        }
        if (originalUserDir != null) {
            System.setProperty("user.dir", originalUserDir);
        }
        Path emptyEnv = tempDir.resolve("empty-config.txt");
        Files.writeString(emptyEnv, "", StandardCharsets.UTF_8);
        EnvFileLoader.prepare(new String[]{"--env-file", emptyEnv.toString()});
    }

    @Test
    void toolsObeySandboxEnvRulesWithTildeAndDollarHome() throws Exception {
        Path fakeHome = Files.createDirectories(tempDir.resolve("home"));
        Path workspace = Files.createDirectories(fakeHome.resolve("workspace"));
        Path m2Dir = Files.createDirectories(fakeHome.resolve(".m2"));
        Path npmDir = Files.createDirectories(fakeHome.resolve(".npm"));
        Path deniedTildeDir = Files.createDirectories(fakeHome.resolve("RuckusMetadata"));
        Path deniedDollarHomeDir = Files.createDirectories(fakeHome.resolve("SecretMetadata"));
        Path outsideDir = Files.createDirectories(tempDir.resolve("outside"));

        Files.writeString(workspace.resolve("App.java"), "public class App {}", StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("app.secret"), "SECRET=123", StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("token.cred"), "PRIVATE KEY", StandardCharsets.UTF_8);
        Files.writeString(m2Dir.resolve("settings.xml"), "<settings/>", StandardCharsets.UTF_8);
        Files.writeString(deniedTildeDir.resolve("meta.txt"), "confidential-tilde", StandardCharsets.UTF_8);
        Files.writeString(deniedDollarHomeDir.resolve("meta.txt"), "confidential-dollar", StandardCharsets.UTF_8);
        Files.writeString(outsideDir.resolve("outside.txt"), "outside", StandardCharsets.UTF_8);

        System.setProperty("user.home", fakeHome.toString());
        System.setProperty("user.dir", workspace.toString());

        Path envFile = tempDir.resolve("sandbox-config.txt");
        Files.write(envFile, List.of(
                "AGENT_SHELL_SANDBOX_WRITABLE_PATHS=~/.m2,$HOME/.npm",
                "AGENT_SHELL_SANDBOX_DENY_PATHS=~/RuckusMetadata,$HOME/SecretMetadata",
                "AGENT_SHELL_SANDBOX_DENY_FILE_NAMES=.env,*.env,.env.*,*.pem,*.key,*.secret,*.cred"
        ), StandardCharsets.UTF_8);
        EnvFileLoader.prepare(new String[]{"--env-file", envFile.toString(), "--workspace", workspace.toString()});

        FileSystemTools fsTools = FileSystemTools.builder()
                .workingDirectory(workspace)
                .allowedDirectory(workspace)
                .build();
        GlobTool globTool = GlobTool.builder()
                .workingDirectory(workspace)
                .build();
        GrepTool grepTool = GrepTool.builder()
                .workingDirectory(workspace)
                .build();

        // 1. FileSystemTools: allowed workspace + AGENT_SHELL_SANDBOX_WRITABLE_PATHS
        assertThat(fsTools.read(workspace.resolve("App.java").toString(), null, null))
                .contains("public class App {}");
        assertThat(fsTools.read("~/.m2/settings.xml", null, null))
                .contains("<settings/>");
        assertThat(fsTools.write("$HOME/.npm/cache.txt", "cached"))
                .contains("Successfully created file");
        assertThat(Files.readString(npmDir.resolve("cache.txt"), StandardCharsets.UTF_8))
                .isEqualTo("cached");

        // Outside allowed/writable directories is denied
        assertThat(fsTools.read(outsideDir.resolve("outside.txt").toString(), null, null))
                .startsWith("Error: Access denied.");

        // Denied paths (~/RuckusMetadata and $HOME/SecretMetadata) are denied for Read, Write, Edit
        assertThat(fsTools.read(deniedTildeDir.resolve("meta.txt").toString(), null, null))
                .startsWith("Error: Access denied.");
        assertThat(fsTools.read("~/RuckusMetadata/meta.txt", null, null))
                .startsWith("Error: Access denied.");
        assertThat(fsTools.read("$HOME/SecretMetadata/meta.txt", null, null))
                .startsWith("Error: Access denied.");
        assertThat(fsTools.write("~/RuckusMetadata/new.txt", "nope"))
                .startsWith("Error: Access denied.");
        assertThat(fsTools.edit("$HOME/SecretMetadata/meta.txt", "confidential-dollar", "changed", false))
                .startsWith("Error: Access denied.");

        // Denied file names (.env, *.env, .env.*, *.pem, *.key, *.secret, *.cred) inside workspace are denied
        for (String deniedFile : List.of(".env", "local.env", ".env.prod", "server.pem", "tls.key", "app.secret", "token.cred")) {
            Path target = workspace.resolve(deniedFile);
            assertThat(fsTools.read(target.toString(), null, null))
                    .as("Read %s", deniedFile)
                    .startsWith("Error: Access denied.");
            assertThat(fsTools.write(target.toString(), "overwrite"))
                    .as("Write %s", deniedFile)
                    .startsWith("Error: Access denied.");
            assertThat(fsTools.edit(target.toString(), "SECRET", "PUBLIC", true))
                    .as("Edit %s", deniedFile)
                    .startsWith("Error: Access denied.");
        }

        // 2. GlobTool: finds App.java, hides denied file names, blocks denied paths
        String globWorkspace = globTool.glob("*", workspace.toString());
        assertThat(globWorkspace)
                .contains("App.java")
                .doesNotContain("app.secret")
                .doesNotContain("token.cred");

        // GlobTool traversing fakeHome skips ~/RuckusMetadata and $HOME/SecretMetadata
        String globHome = globTool.glob("**/*", fakeHome.toString());
        assertThat(globHome)
                .contains("App.java")
                .doesNotContain("RuckusMetadata")
                .doesNotContain("SecretMetadata")
                .doesNotContain("app.secret")
                .doesNotContain("token.cred");

        // GlobTool directly targeting denied paths returns Access denied
        assertThat(globTool.glob("*", "~/RuckusMetadata"))
                .startsWith("Error: Access denied.");
        assertThat(globTool.glob("*", "$HOME/SecretMetadata"))
                .startsWith("Error: Access denied.");

        // GlobTool works on writable paths with ~ and $HOME
        assertThat(globTool.glob("*.xml", "~/.m2"))
                .contains("settings.xml");
        assertThat(globTool.glob("*.txt", "$HOME/.npm"))
                .contains("cache.txt");

        // 3. GrepTool: finds matches in App.java, skips denied file names and denied directories
        String grepSecret = grepTool.grep("SECRET|PRIVATE|App", workspace.toString(), null,
                GrepTool.OutputMode.files_with_matches, null, null, null, null, null, null, null, null, null);
        assertThat(grepSecret)
                .contains("App.java")
                .doesNotContain("app.secret")
                .doesNotContain("token.cred");

        String grepHome = grepTool.grep("confidential|App", fakeHome.toString(), null,
                GrepTool.OutputMode.files_with_matches, null, null, null, null, null, null, null, null, null);
        assertThat(grepHome)
                .contains("App.java")
                .doesNotContain("RuckusMetadata")
                .doesNotContain("SecretMetadata");

        // GrepTool directly targeting denied paths or denied files returns Access denied
        assertThat(grepTool.grep("confidential", "~/RuckusMetadata", null,
                GrepTool.OutputMode.files_with_matches, null, null, null, null, null, null, null, null, null))
                .startsWith("Error: Access denied.");
        assertThat(grepTool.grep("confidential", "$HOME/SecretMetadata", null,
                GrepTool.OutputMode.files_with_matches, null, null, null, null, null, null, null, null, null))
                .startsWith("Error: Access denied.");
        for (String deniedFile : List.of(".env", "local.env", ".env.prod", "server.pem", "tls.key", "app.secret", "token.cred")) {
            assertThat(grepTool.grep("SECRET", workspace.resolve(deniedFile).toString(), null,
                    GrepTool.OutputMode.files_with_matches, null, null, null, null, null, null, null, null, null))
                    .as("Grep %s", deniedFile)
                    .startsWith("Error: Access denied.");
        }
    }
}
