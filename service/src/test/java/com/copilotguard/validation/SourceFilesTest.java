package com.copilotguard.validation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.copilotguard.diff.FilePatch;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SourceFilesTest {

    @TempDir Path dir;

    private static FilePatch patch(String path) {
        return new FilePatch(path, path, List.of());
    }

    @Test
    void refusesPathsOutsideTheWorkspace() {
        assertThat(SourceFiles.isSafePath("src/main/java/A.java")).isTrue();
        for (String path : List.of("../A.java", "/etc/passwd", "a/../../A.java", "a\\b", "")) {
            assertThat(SourceFiles.isSafePath(path)).as(path).isFalse();
        }
        assertThatThrownBy(() -> SourceFiles.write(dir, Map.of("../A.java", "x")))
                .isInstanceOf(ValidationException.class);
    }

    @Test
    void readsOnlyChangedJavaFilesInsideTheWorkspace() throws Exception {
        Path workspace = Files.createDirectory(dir.resolve("workspace"));
        Path secret = Files.writeString(dir.resolve("Secret.java"), "host file");
        SourceFiles.write(workspace, Map.of("a/A.java", "class A {}", "a/B.java", "class B {}"));
        Files.createSymbolicLink(workspace.resolve("a/Link.java"), secret);

        assertThat(
                        SourceFiles.readChanged(
                                workspace,
                                List.of(
                                        patch("a/A.java"),
                                        patch("a/Link.java"),
                                        patch("../Secret.java"),
                                        patch("missing/C.java"),
                                        patch("notes.txt"))))
                .containsExactly(Map.entry("a/A.java", "class A {}"));
    }

    @Test
    void namesChangedClassesFromSourceOrPath() {
        assertThat(
                        SourceFiles.changedClasses(
                                List.of(
                                        patch("src/main/java/com/example/A.java"),
                                        patch("odd/place/B.java"),
                                        patch("src/test/java/com/example/ATest.java"),
                                        patch("README.md")),
                                Map.of("odd/place/B.java", "// B\npackage com.other;\nclass B {}")))
                .containsExactly("com.example.A", "com.other.B");
    }
}
