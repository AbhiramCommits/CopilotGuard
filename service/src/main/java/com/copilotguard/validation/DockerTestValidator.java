package com.copilotguard.validation;

import com.copilotguard.config.CopilotGuardProperties;
import com.copilotguard.domain.ValidationStatus;
import com.copilotguard.llm.GeneratedTestFile;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.springframework.stereotype.Component;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

@Component
public class DockerTestValidator implements TestValidator {

    private static final Pattern INITIALIZED = Pattern.compile("Initializing '([^']+)'");

    private final CopilotGuardProperties properties;
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(
                    r -> {
                        Thread thread = new Thread(r, "validation-timeout-killer");
                        thread.setDaemon(true);
                        return thread;
                    });

    public DockerTestValidator(CopilotGuardProperties properties) {
        this.properties = properties;
    }

    @Override
    public List<TestValidationResult> validate(ValidationRequest request) {
        CopilotGuardProperties.Validation config = properties.validation();
        Path junitJar = Path.of(config.junitConsoleJar());
        if (!Files.isRegularFile(junitJar)) {
            throw new ValidationException("junit console standalone jar not found at " + junitJar);
        }
        Path workspace = request.workspaceDir();
        List<Path> containerTestPaths = copyTestsIntoWorkspace(workspace, request.tests());
        Path reportsDir = createTempDir("copilotguard-reports");
        try (GenericContainer<?> container =
                new GenericContainer<>(DockerImageName.parse(config.image()))) {
            container
                    .withCommand("sleep", "infinity")
                    .withWorkingDirectory("/workspace")
                    .withFileSystemBind(
                            workspace.toAbsolutePath().toString(), "/workspace", BindMode.READ_ONLY)
                    .withFileSystemBind(
                            reportsDir.toAbsolutePath().toString(),
                            "/tmp/reports",
                            BindMode.READ_WRITE)
                    .withFileSystemBind(
                            junitJar.toAbsolutePath().toString(),
                            "/tmp/junit-console-standalone.jar",
                            BindMode.READ_ONLY)
                    .withTmpFs(Map.of("/tmp", "rw"))
                    .withCreateContainerCmdModifier(
                            cmd ->
                                    cmd.withHostConfig(
                                            cmd.getHostConfig()
                                                    .withNetworkMode("none")
                                                    .withReadonlyRootfs(true)
                                                    .withMemory(config.memoryMb() * 1024L * 1024L)
                                                    .withMemorySwap(
                                                            config.memoryMb() * 1024L * 1024L)
                                                    .withCpuPeriod(100_000L)
                                                    .withCpuQuota(
                                                            (long) (config.cpus() * 100_000L))));
            container.start();

            List<TestValidationResult> results = new ArrayList<>();
            for (int i = 0; i < request.tests().size(); i++) {
                GeneratedTestFile test = request.tests().get(i);
                results.add(
                        validateFile(
                                container,
                                test,
                                containerTestPaths.get(i),
                                reportsDir,
                                i,
                                request.changedClasses()));
            }
            return results;
        } finally {
            deleteRecursively(reportsDir);
        }
    }

    private TestValidationResult validateFile(
            GenericContainer<?> container,
            GeneratedTestFile test,
            Path containerTestPath,
            Path reportsRoot,
            int index,
            Set<String> changedClasses) {
        CopilotGuardProperties.Validation config = properties.validation();
        String packageName = SourceFiles.packageOf(test.content());
        String className =
                (packageName.isEmpty() ? "" : packageName + ".") + simpleClassName(test.path());
        String classesDir = "/tmp/out-" + index;
        String containerPath = "/workspace/" + containerTestPath.toString().replace('\\', '/');

        ExecResult compile =
                execWithTimeout(
                        container,
                        config.compileTimeout(),
                        "sh",
                        "-c",
                        "mkdir -p "
                                + classesDir
                                + " && find /workspace -name '*.java' -not -path '/workspace/.copilotguard-tests/*' -print > /tmp/sources.txt"
                                + " && echo '"
                                + containerPath
                                + "' >> /tmp/sources.txt"
                                + " && timeout -k 5 "
                                + config.compileTimeout().toSeconds()
                                + " javac -nowarn -d "
                                + classesDir
                                + " -cp /tmp/junit-console-standalone.jar @/tmp/sources.txt");
        if (compile.getExitCode() != 0) {
            return new TestValidationResult(
                    test,
                    ValidationStatus.COMPILE_FAIL,
                    "javac failed: " + head(compile.getStderr(), 500));
        }

        TestRun run1 = runTests(container, className, classesDir, reportsRoot, index + "-1");
        TestRun run2 = runTests(container, className, classesDir, reportsRoot, index + "-2");
        if (run1.passed() != run2.passed()) {
            return new TestValidationResult(
                    test,
                    ValidationStatus.FLAKY,
                    "non-deterministic result: run 1 "
                            + (run1.passed() ? "passed" : "failed")
                            + ", run 2 "
                            + (run2.passed() ? "passed" : "failed"));
        }
        if (!run1.passed()) {
            return new TestValidationResult(
                    test, ValidationStatus.TEST_FAIL, "failed in both runs: " + run1.detail());
        }
        if (!TestAssertions.hasAssertion(test.content())) {
            return new TestValidationResult(
                    test, ValidationStatus.VACUOUS, "passes, but asserts nothing");
        }
        if (!changedClasses.isEmpty()
                && changedClasses.stream().noneMatch(run1.initializedClasses()::contains)) {
            return new TestValidationResult(
                    test,
                    ValidationStatus.VACUOUS,
                    "passes, but never runs the changed code: "
                            + String.join(", ", changedClasses));
        }
        return new TestValidationResult(
                test, ValidationStatus.PASSING, "tests passed in both runs");
    }

    private TestRun runTests(
            GenericContainer<?> container,
            String className,
            String classesDir,
            Path reportsRoot,
            String runName) {
        Duration limit = properties.validation().runTimeout();
        Path hostDir = reportsRoot.resolve("run-" + runName);
        String containerDir = "/tmp/reports/run-" + runName;
        // The JVM logs each class that it initializes: that shows whether the changed code ran.
        ExecResult result =
                execWithTimeout(
                        container,
                        limit,
                        "sh",
                        "-c",
                        "mkdir -p "
                                + containerDir
                                + " && timeout -k 5 "
                                + limit.toSeconds()
                                + " java -Xlog:class+init=info:file="
                                + containerDir
                                + "/classes.log:none:filecount=0"
                                + " -jar /tmp/junit-console-standalone.jar execute"
                                + " --class-path "
                                + classesDir
                                + " --select-class '"
                                + className
                                + "' --reports-dir "
                                + containerDir
                                + " --disable-ansi-colors");
        if (result.getExitCode() == 124 || result.getExitCode() == 137) {
            return new TestRun(false, "stopped after " + limit.toSeconds() + " s", Set.of());
        }
        ReportSummary summary = parseReports(hostDir);
        boolean passed =
                result.getExitCode() == 0
                        && summary.tests() > 0
                        && summary.failures() == 0
                        && summary.errors() == 0;
        String detail =
                summary.tests() == 0
                        ? "no test was found or run"
                        : head(summary.firstFailure(), 500);
        return new TestRun(passed, detail, initializedClasses(hostDir.resolve("classes.log")));
    }

    private static Set<String> initializedClasses(Path log) {
        Set<String> names = new HashSet<>();
        if (!Files.isRegularFile(log)) {
            return names;
        }
        try {
            Matcher matcher =
                    INITIALIZED.matcher(Files.readString(log, StandardCharsets.ISO_8859_1));
            while (matcher.find()) {
                // Outer$Inner counts as Outer.
                names.add(matcher.group(1).replace('/', '.').replaceFirst("\\$.*", ""));
            }
        } catch (IOException ex) {
            throw new ValidationException("failed to read the class log", ex);
        }
        return names;
    }

    private ReportSummary parseReports(Path reportsDir) {
        int tests = 0;
        int failures = 0;
        int errors = 0;
        String firstFailure = "";
        try (Stream<Path> files = Files.list(reportsDir)) {
            for (Path xml : files.filter(path -> path.toString().endsWith(".xml")).toList()) {
                Document document = parseXml(xml);
                NodeList suites = document.getElementsByTagName("testsuite");
                for (int i = 0; i < suites.getLength(); i++) {
                    Element suite = (Element) suites.item(i);
                    tests += intAttribute(suite, "tests");
                    failures += intAttribute(suite, "failures");
                    errors += intAttribute(suite, "errors");
                }
                for (String tag : List.of("failure", "error")) {
                    NodeList failed = document.getElementsByTagName(tag);
                    if (firstFailure.isEmpty() && failed.getLength() > 0) {
                        Element element = (Element) failed.item(0);
                        firstFailure =
                                ((Element) element.getParentNode()).getAttribute("name")
                                        + ": "
                                        + element.getAttribute("type")
                                        + " "
                                        + element.getAttribute("message");
                    }
                }
            }
        } catch (IOException ex) {
            return new ReportSummary(0, 0, 0, "");
        }
        return new ReportSummary(tests, failures, errors, firstFailure);
    }

    private static Document parseXml(Path xml) {
        try (InputStream in = Files.newInputStream(xml)) {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            return builder.parse(in);
        } catch (Exception ex) {
            throw new ValidationException("failed to parse surefire report " + xml, ex);
        }
    }

    private static int intAttribute(Element element, String name) {
        String value = element.getAttribute(name);
        return value.isBlank() ? 0 : Integer.parseInt(value);
    }

    private ExecResult execWithTimeout(
            GenericContainer<?> container, Duration timeout, String... command) {
        ScheduledFuture<?> killer =
                scheduler.schedule(
                        () -> {
                            try {
                                container
                                        .getDockerClient()
                                        .stopContainerCmd(container.getContainerId())
                                        .withTimeout(5)
                                        .exec();
                            } catch (RuntimeException ignored) {
                                // container already gone
                            }
                        },
                        // Backstop: the command inside has its own, shorter limit.
                        timeout.plusSeconds(30).toMillis(),
                        TimeUnit.MILLISECONDS);
        try {
            return container.execInContainer(command);
        } catch (IOException | InterruptedException ex) {
            throw new ValidationException("failed to execute command in validation container", ex);
        } finally {
            killer.cancel(false);
        }
    }

    private static List<Path> copyTestsIntoWorkspace(
            Path workspace, List<GeneratedTestFile> tests) {
        List<Path> paths = new ArrayList<>();
        try {
            Path testsRoot = workspace.resolve(".copilotguard-tests");
            for (int i = 0; i < tests.size(); i++) {
                Path target =
                        testsRoot
                                .resolve(String.valueOf(i + 1))
                                .resolve(simpleClassName(tests.get(i).path()) + ".java");
                Files.createDirectories(target.getParent());
                Files.writeString(target, tests.get(i).content());
                paths.add(workspace.relativize(target));
            }
        } catch (IOException ex) {
            throw new ValidationException("failed to stage generated tests in workspace", ex);
        }
        return paths;
    }

    private static String simpleClassName(String filePath) {
        String name = filePath.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        name = name.replace(".java", "");
        return name.matches("[A-Za-z_$][A-Za-z0-9_$]*") ? name : "GeneratedTest";
    }

    private static String head(String text, int maxLength) {
        String trimmed = text == null ? "" : text.strip();
        return trimmed.length() <= maxLength ? trimmed : trimmed.substring(0, maxLength) + "...";
    }

    private static Path createTempDir(String prefix) {
        try {
            return Files.createTempDirectory(prefix);
        } catch (IOException ex) {
            throw new ValidationException("failed to create temporary directory", ex);
        }
    }

    private static void deleteRecursively(Path dir) {
        try (var paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder())
                    .forEach(
                            path -> {
                                try {
                                    Files.deleteIfExists(path);
                                } catch (IOException ignored) {
                                    // best effort cleanup
                                }
                            });
        } catch (IOException ignored) {
            // best effort cleanup
        }
    }

    private record ReportSummary(int tests, int failures, int errors, String firstFailure) {}

    private record TestRun(boolean passed, String detail, Set<String> initializedClasses) {}
}
