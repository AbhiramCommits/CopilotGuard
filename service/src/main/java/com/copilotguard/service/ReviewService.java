package com.copilotguard.service;

import com.copilotguard.api.ReviewRequest;
import com.copilotguard.api.ReviewResponse;
import com.copilotguard.audit.AuditService;
import com.copilotguard.audit.BlockedSecretException;
import com.copilotguard.audit.PromptRedactor;
import com.copilotguard.audit.RedactionHit;
import com.copilotguard.audit.RedactionResult;
import com.copilotguard.config.CopilotGuardProperties;
import com.copilotguard.conventions.ConventionViolation;
import com.copilotguard.conventions.ConventionsLoader;
import com.copilotguard.conventions.ConventionsValidator;
import com.copilotguard.conventions.CopilotGuardConventions;
import com.copilotguard.cost.CostGuard;
import com.copilotguard.cost.CostLimitExceededException;
import com.copilotguard.diff.DiffRenderer;
import com.copilotguard.diff.FilePatch;
import com.copilotguard.diff.UnifiedDiffParser;
import com.copilotguard.domain.CommentCategory;
import com.copilotguard.domain.CompileStatus;
import com.copilotguard.domain.GeneratedTest;
import com.copilotguard.domain.GeneratedTestRepository;
import com.copilotguard.domain.HumanVerdict;
import com.copilotguard.domain.PassStatus;
import com.copilotguard.domain.ReviewComment;
import com.copilotguard.domain.ReviewCommentRepository;
import com.copilotguard.domain.ReviewRun;
import com.copilotguard.domain.ReviewRunRepository;
import com.copilotguard.domain.ReviewRunStatus;
import com.copilotguard.domain.ValidationStatus;
import com.copilotguard.github.GitHubClient;
import com.copilotguard.llm.GeneratedTestFile;
import com.copilotguard.llm.LlmClient;
import com.copilotguard.llm.LlmException;
import com.copilotguard.llm.ReviewCommentSuggestion;
import com.copilotguard.llm.ReviewGenerationResult;
import com.copilotguard.llm.TestGenerationResult;
import com.copilotguard.prompt.PromptRenderer;
import com.copilotguard.prompt.PromptTemplate;
import com.copilotguard.prompt.PromptTemplateRegistry;
import com.copilotguard.validation.GitHubWorkspaceProvider;
import com.copilotguard.validation.SourceFiles;
import com.copilotguard.validation.SyntheticWorkspaceProvider;
import com.copilotguard.validation.TestValidationResult;
import com.copilotguard.validation.TestValidator;
import com.copilotguard.validation.ValidationRequest;
import com.copilotguard.validation.WorkspaceProvider;
import com.copilotguard.validation.WorkspaceSpec;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.yaml.snakeyaml.Yaml;

@Service
public class ReviewService {

    private final ReviewRunRepository reviewRunRepository;
    private final GeneratedTestRepository generatedTestRepository;
    private final ReviewCommentRepository reviewCommentRepository;
    private final UnifiedDiffParser diffParser;
    private final DiffRenderer diffRenderer;
    private final GitHubClient gitHubClient;
    private final ConventionsLoader conventionsLoader;
    private final ConventionsValidator conventionsValidator;
    private final PromptTemplateRegistry templateRegistry;
    private final PromptRenderer promptRenderer;
    private final LlmClient llmClient;
    private final PromptRedactor promptRedactor;
    private final AuditService auditService;
    private final TestValidator testValidator;
    private final GitHubWorkspaceProvider gitHubWorkspaceProvider;
    private final SyntheticWorkspaceProvider syntheticWorkspaceProvider;
    private final CostGuard costGuard;
    private final MeterRegistry meterRegistry;
    private final CopilotGuardProperties properties;
    private final Yaml yaml = new Yaml();

    /** A failing test is returned too, never as accepted: it may have found a bug. */
    private static final Set<ValidationStatus> RETURNED_CONTENT =
            EnumSet.of(ValidationStatus.PASSING, ValidationStatus.TEST_FAIL);

    public ReviewService(
            ReviewRunRepository reviewRunRepository,
            GeneratedTestRepository generatedTestRepository,
            ReviewCommentRepository reviewCommentRepository,
            UnifiedDiffParser diffParser,
            DiffRenderer diffRenderer,
            GitHubClient gitHubClient,
            ConventionsLoader conventionsLoader,
            ConventionsValidator conventionsValidator,
            PromptTemplateRegistry templateRegistry,
            PromptRenderer promptRenderer,
            LlmClient llmClient,
            PromptRedactor promptRedactor,
            AuditService auditService,
            TestValidator testValidator,
            GitHubWorkspaceProvider gitHubWorkspaceProvider,
            SyntheticWorkspaceProvider syntheticWorkspaceProvider,
            CostGuard costGuard,
            MeterRegistry meterRegistry,
            CopilotGuardProperties properties) {
        this.reviewRunRepository = reviewRunRepository;
        this.generatedTestRepository = generatedTestRepository;
        this.reviewCommentRepository = reviewCommentRepository;
        this.diffParser = diffParser;
        this.diffRenderer = diffRenderer;
        this.gitHubClient = gitHubClient;
        this.conventionsLoader = conventionsLoader;
        this.conventionsValidator = conventionsValidator;
        this.templateRegistry = templateRegistry;
        this.promptRenderer = promptRenderer;
        this.llmClient = llmClient;
        this.promptRedactor = promptRedactor;
        this.auditService = auditService;
        this.testValidator = testValidator;
        this.gitHubWorkspaceProvider = gitHubWorkspaceProvider;
        this.syntheticWorkspaceProvider = syntheticWorkspaceProvider;
        this.costGuard = costGuard;
        this.meterRegistry = meterRegistry;
        this.properties = properties;
    }

    public ReviewResponse createReview(ReviewRequest request) {
        DiffSource source = resolveDiff(request);
        List<FilePatch> patches = diffParser.parse(source.diff());
        CopilotGuardConventions conventions = resolveConventions(request, source);
        PromptTemplate testTemplate =
                templateRegistry.resolve(
                        StringUtils.hasText(request.testPromptTemplateId())
                                ? request.testPromptTemplateId()
                                : "generate_tests");
        PromptTemplate reviewTemplate =
                templateRegistry.resolve(
                        StringUtils.hasText(request.reviewPromptTemplateId())
                                ? request.reviewPromptTemplateId()
                                : "review_diff");

        ReviewRun run = new ReviewRun();
        run.setRepo(source.repo());
        run.setBaseSha(source.baseSha());
        run.setHeadSha(source.headSha());
        run.setPromptTemplateId(testTemplate.id() + ":" + testTemplate.version());
        run.setStatus(ReviewRunStatus.IN_PROGRESS);
        run.setCreatedAt(Instant.now());
        reviewRunRepository.save(run);

        Path workspace = null;
        List<String> degradations = new ArrayList<>();
        try {
            if (StringUtils.hasText(source.cloneUrl()) || !request.sourceFiles().isEmpty()) {
                workspace = prepareWorkspace(source);
                SourceFiles.write(workspace, request.sourceFiles());
            }
            Map<String, String> changedSources = SourceFiles.readChanged(workspace, patches);
            RedactionResult diffRedaction = promptRedactor.redact(source.diff());
            RedactionResult sourceRedaction =
                    changedSources.isEmpty()
                            ? new RedactionResult("(not available)", List.of())
                            : promptRedactor.redact(
                                    renderSources(changedSources, request.sourceFiles()));
            RedactionResult redaction =
                    new RedactionResult(
                            diffRedaction.redacted(),
                            Stream.concat(
                                            diffRedaction.hits().stream(),
                                            sourceRedaction.hits().stream())
                                    .distinct()
                                    .toList());
            if (redaction.hasBlocker() && !request.allowRedactedSend()) {
                failRun(run);
                auditService.recordBlocked(run, redaction);
                throw new BlockedSecretException(
                        "diff contains BLOCKER-class secrets: "
                                + redaction.hits().stream()
                                        .filter(RedactionHit::blocker)
                                        .map(RedactionHit::name)
                                        .sorted()
                                        .collect(Collectors.joining(", "))
                                + ". Set allowRedactedSend=true to send redacted content.");
            }

            List<FilePatch> redactedPatches = diffParser.parse(redaction.redacted());
            Map<String, Object> context =
                    Map.of(
                            "sources", sourceRedaction.redacted(),
                            "numberedDiff",
                                    Objects.toString(
                                            diffRenderer.renderNumbered(redactedPatches), ""),
                            "repo", source.repo(),
                            "baseSha", source.baseSha(),
                            "headSha", source.headSha(),
                            "diff", diffRenderer.render(redactedPatches),
                            "conventions", conventionsToText(conventions));

            BigDecimal spent = BigDecimal.ZERO;
            long repairTokensIn = 0;
            long repairTokensOut = 0;
            TestGenerationResult testResult = null;
            ReviewGenerationResult reviewResult = null;

            String testPrompt = promptRenderer.render(testTemplate, context);
            try {
                testResult = llmClient.generateTests(testPrompt);
                spent = spent.add(testResult.usage().costUsd());
                costGuard.verifyWithinBudget(spent);
                auditService.record(
                        run,
                        testTemplate,
                        testPrompt,
                        testResult.rawResponse(),
                        testResult.model(),
                        testResult.latencyMs(),
                        testResult.usage(),
                        redaction.hits());
            } catch (LlmException ex) {
                degradations.add("test generation unavailable: " + ex.getMessage());
            }

            String reviewPrompt = promptRenderer.render(reviewTemplate, context);
            try {
                costGuard.verifyWithinBudget(spent);
                reviewResult = llmClient.reviewDiff(reviewPrompt);
                spent = spent.add(reviewResult.usage().costUsd());
                costGuard.verifyWithinBudget(spent);
                auditService.record(
                        run,
                        reviewTemplate,
                        reviewPrompt,
                        reviewResult.rawResponse(),
                        reviewResult.model(),
                        reviewResult.latencyMs(),
                        reviewResult.usage(),
                        redaction.hits());
            } catch (LlmException ex) {
                degradations.add("review unavailable: " + ex.getMessage());
            }

            List<GeneratedTestFile> files = testResult != null ? testResult.files() : List.of();
            if (workspace == null && !files.isEmpty()) {
                workspace = prepareWorkspace(source);
            }
            List<TestValidationResult> validationResults =
                    files.isEmpty()
                            ? List.of()
                            : testValidator.validate(
                                    new ValidationRequest(
                                            workspace,
                                            files,
                                            SourceFiles.changedClasses(patches, changedSources)));
            for (int attempt = 0; attempt < repairAttempts(); attempt++) {
                Repair repair =
                        repairCompileErrors(
                                run,
                                validationResults,
                                context,
                                workspace,
                                SourceFiles.changedClasses(patches, changedSources),
                                spent,
                                degradations);
                validationResults = repair.results();
                spent = repair.spent();
                repairTokensIn += repair.tokensIn();
                repairTokensOut += repair.tokensOut();
            }
            files = withRepairs(files, validationResults);
            List<GeneratedTest> tests = persistTests(run, testResult, files, validationResults);
            boolean hasFailingTest =
                    validationResults.stream()
                            .anyMatch(result -> result.status() == ValidationStatus.TEST_FAIL);
            CommentGrounding.Result grounded =
                    CommentGrounding.check(
                            reviewResult == null ? List.of() : reviewResult.comments(), patches);
            List<ReviewComment> comments =
                    persistComments(
                            run,
                            grounded.kept(),
                            hasFailingTest,
                            conventionsValidator.validate(files, conventions));

            run.setTokenInput(tokensIn(testResult, reviewResult) + repairTokensIn);
            run.setTokenOutput(tokensOut(testResult, reviewResult) + repairTokensOut);
            run.setCostUsd(spent);
            run.setStatus(
                    degradations.isEmpty() ? ReviewRunStatus.SUCCEEDED : ReviewRunStatus.PARTIAL);
            reviewRunRepository.save(run);
            meterRegistry.counter("copilotguard.reviews.succeeded").increment();
            return toResponse(run, tests, comments, grounded.discarded(), files, degradations);
        } catch (CostLimitExceededException ex) {
            failRun(run);
            meterRegistry.counter("copilotguard.reviews.failed").increment();
            throw ex;
        } catch (RuntimeException ex) {
            failRun(run);
            meterRegistry.counter("copilotguard.reviews.failed").increment();
            throw ex;
        } finally {
            if (workspace != null) {
                deleteRecursively(workspace);
            }
        }
    }

    private void failRun(ReviewRun run) {
        run.setStatus(ReviewRunStatus.FAILED);
        reviewRunRepository.save(run);
    }

    private static long tokensIn(
            TestGenerationResult testResult, ReviewGenerationResult reviewResult) {
        return (long) (testResult == null ? 0 : testResult.usage().tokensIn())
                + (reviewResult == null ? 0 : reviewResult.usage().tokensIn());
    }

    private static long tokensOut(
            TestGenerationResult testResult, ReviewGenerationResult reviewResult) {
        return (long) (testResult == null ? 0 : testResult.usage().tokensOut())
                + (reviewResult == null ? 0 : reviewResult.usage().tokensOut());
    }

    private int repairAttempts() {
        return properties.validation() == null ? 0 : properties.validation().repairAttempts();
    }

    private static List<GeneratedTestFile> withRepairs(
            List<GeneratedTestFile> files, List<TestValidationResult> results) {
        return results.isEmpty()
                ? files
                : results.stream().map(TestValidationResult::test).toList();
    }

    /** Sends each test that does not compile back to the model once, with the compiler output. */
    private Repair repairCompileErrors(
            ReviewRun run,
            List<TestValidationResult> results,
            Map<String, Object> context,
            Path workspace,
            Set<String> changedClasses,
            BigDecimal spentSoFar,
            List<String> degradations) {
        PromptTemplate template = templateRegistry.latest("repair_test");
        List<TestValidationResult> repaired = new ArrayList<>(results);
        BigDecimal spent = spentSoFar;
        long tokensIn = 0;
        long tokensOut = 0;
        for (int i = 0; i < results.size(); i++) {
            TestValidationResult failed = results.get(i);
            if (failed.status() != ValidationStatus.COMPILE_FAIL) {
                continue;
            }
            // javac quotes source lines from the workspace, which has not been redacted.
            RedactionResult error = promptRedactor.redact(failed.detail());
            Map<String, Object> repairContext = new HashMap<>(context);
            repairContext.put("path", failed.test().path());
            repairContext.put("test", failed.test().content());
            repairContext.put("error", error.redacted());
            String prompt = promptRenderer.render(template, repairContext);
            try {
                costGuard.verifyWithinBudget(spent);
                TestGenerationResult result = llmClient.generateTests(prompt);
                spent = spent.add(result.usage().costUsd());
                tokensIn += result.usage().tokensIn();
                tokensOut += result.usage().tokensOut();
                auditService.record(
                        run,
                        template,
                        prompt,
                        result.rawResponse(),
                        result.model(),
                        result.latencyMs(),
                        result.usage(),
                        error.hits());
                GeneratedTestFile test =
                        new GeneratedTestFile(
                                failed.test().path(), result.files().get(0).content());
                repaired.set(
                        i,
                        testValidator
                                .validate(
                                        new ValidationRequest(
                                                workspace, List.of(test), changedClasses))
                                .get(0));
            } catch (LlmException ex) {
                degradations.add("test repair unavailable: " + ex.getMessage());
            }
        }
        return new Repair(List.copyOf(repaired), spent, tokensIn, tokensOut);
    }

    private static String renderSources(Map<String, String> changed, Map<String, String> provided) {
        Map<String, String> sources = new LinkedHashMap<>(changed);
        provided.forEach(sources::putIfAbsent);
        return sources.entrySet().stream()
                .map(entry -> "### " + entry.getKey() + "\n```java\n" + entry.getValue() + "\n```")
                .collect(Collectors.joining("\n"));
    }

    private Path prepareWorkspace(DiffSource source) {
        WorkspaceSpec spec =
                new WorkspaceSpec(
                        source.repo(), source.cloneUrl(), source.headSha(), source.baseSha());
        WorkspaceProvider provider =
                StringUtils.hasText(source.cloneUrl())
                        ? gitHubWorkspaceProvider
                        : syntheticWorkspaceProvider;
        return provider.prepare(spec);
    }

    private DiffSource resolveDiff(ReviewRequest request) {
        if (StringUtils.hasText(request.diff())) {
            return new DiffSource("local", "unknown", "unknown", null, request.diff());
        }
        GitHubClient.PrInfo info =
                gitHubClient.getPrInfo(request.owner(), request.repo(), request.prNumber());
        String diff = gitHubClient.getPrDiff(request.owner(), request.repo(), request.prNumber());
        return new DiffSource(
                request.owner() + "/" + request.repo(),
                info.baseSha(),
                info.headSha(),
                info.cloneUrl(),
                diff);
    }

    private CopilotGuardConventions resolveConventions(ReviewRequest request, DiffSource source) {
        if (StringUtils.hasText(request.conventions())) {
            return conventionsLoader.parse(request.conventions());
        }
        if (StringUtils.hasText(request.owner())) {
            return gitHubClient
                    .fetchConventionsYaml(request.owner(), request.repo())
                    .map(conventionsLoader::parse)
                    .orElseGet(ConventionsLoader::defaults);
        }
        return ConventionsLoader.defaults();
    }

    private List<GeneratedTest> persistTests(
            ReviewRun run,
            TestGenerationResult result,
            List<GeneratedTestFile> files,
            List<TestValidationResult> validationResults) {
        if (result == null) {
            return List.of();
        }
        Map<String, TestValidationResult> byPath =
                validationResults.stream()
                        .collect(
                                Collectors.toMap(
                                        v -> v.test().path(), Function.identity(), (a, b) -> a));
        List<GeneratedTest> saved = new ArrayList<>();
        for (GeneratedTestFile file : files) {
            TestValidationResult validation = byPath.get(file.path());
            GeneratedTest test = new GeneratedTest();
            test.setReviewRunId(run.getId());
            test.setFilePath(file.path());
            test.setSource("anthropic:" + result.model());
            if (validation == null) {
                test.setCompileStatus(CompileStatus.PENDING);
                test.setPassStatus(PassStatus.PENDING);
                test.setValidationStatus(ValidationStatus.PENDING);
            } else {
                test.setValidationStatus(validation.status());
                test.setValidationDetail(validation.detail());
                switch (validation.status()) {
                    case COMPILE_FAIL -> {
                        test.setCompileStatus(CompileStatus.FAILURE);
                        test.setPassStatus(PassStatus.PENDING);
                    }
                    case TEST_FAIL, FLAKY -> {
                        test.setCompileStatus(CompileStatus.SUCCESS);
                        test.setPassStatus(PassStatus.FAILED);
                    }
                    case PASSING, VACUOUS -> {
                        test.setCompileStatus(CompileStatus.SUCCESS);
                        test.setPassStatus(PassStatus.PASSED);
                    }
                    case PENDING -> {
                        test.setCompileStatus(CompileStatus.PENDING);
                        test.setPassStatus(PassStatus.PENDING);
                    }
                }
            }
            saved.add(generatedTestRepository.save(test));
        }
        return saved;
    }

    private List<ReviewComment> persistComments(
            ReviewRun run,
            List<ReviewCommentSuggestion> suggestions,
            boolean hasFailingTest,
            List<ConventionViolation> violations) {
        List<ReviewComment> saved = new ArrayList<>();
        for (ReviewCommentSuggestion suggestion : suggestions) {
            ReviewComment comment = new ReviewComment();
            comment.setReviewRunId(run.getId());
            comment.setFilePath(suggestion.file());
            comment.setLine(suggestion.line());
            comment.setSeverity(suggestion.severity());
            comment.setCategory(suggestion.category());
            String body = suggestion.body();
            if (suggestion.suggestedFix() != null && !suggestion.suggestedFix().isBlank()) {
                body = body + "\n\nSuggested fix: " + suggestion.suggestedFix();
            }
            comment.setBody(body);
            comment.setSupportedByFailingTest(
                    hasFailingTest && suggestion.category() == CommentCategory.BUG);
            comment.setHumanVerdict(HumanVerdict.PENDING);
            saved.add(reviewCommentRepository.save(comment));
        }
        for (ConventionViolation violation : violations) {
            ReviewComment comment = new ReviewComment();
            comment.setReviewRunId(run.getId());
            comment.setFilePath(violation.filePath());
            comment.setLine(violation.line());
            comment.setSeverity(violation.severity());
            comment.setCategory(CommentCategory.CONVENTIONS);
            comment.setBody(violation.message());
            comment.setHumanVerdict(HumanVerdict.PENDING);
            saved.add(reviewCommentRepository.save(comment));
        }
        return saved;
    }

    private String conventionsToText(CopilotGuardConventions conventions) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("testClassNamePattern", conventions.testClassNamePattern());
        map.put("bannedApis", conventions.bannedApis());
        map.put("requiredTestAnnotations", conventions.requiredTestAnnotations());
        map.put("maxMethodLength", conventions.maxMethodLength());
        return yaml.dump(map);
    }

    private ReviewResponse toResponse(
            ReviewRun run,
            List<GeneratedTest> tests,
            List<ReviewComment> comments,
            List<String> discardedComments,
            List<GeneratedTestFile> generatedFiles,
            List<String> degradations) {
        Map<String, String> contentByPath =
                generatedFiles.stream()
                        .collect(
                                Collectors.toMap(
                                        GeneratedTestFile::path,
                                        GeneratedTestFile::content,
                                        (a, b) -> a));
        return new ReviewResponse(
                run.getId(),
                run.getRepo(),
                run.getBaseSha(),
                run.getHeadSha(),
                run.getPromptTemplateId(),
                run.getStatus().name(),
                run.getTokenInput() == null ? 0 : run.getTokenInput(),
                run.getTokenOutput() == null ? 0 : run.getTokenOutput(),
                run.getCostUsd(),
                tests.stream()
                        .map(
                                t ->
                                        new ReviewResponse.TestSummary(
                                                t.getFilePath(),
                                                t.getCompileStatus().name(),
                                                t.getPassStatus().name(),
                                                t.getValidationStatus().name(),
                                                t.getValidationStatus() == ValidationStatus.PASSING,
                                                t.getValidationDetail(),
                                                RETURNED_CONTENT.contains(t.getValidationStatus())
                                                        ? contentByPath.get(t.getFilePath())
                                                        : null))
                        .toList(),
                comments.stream()
                        .map(
                                c ->
                                        new ReviewResponse.CommentSummary(
                                                c.getId(),
                                                c.getFilePath(),
                                                c.getLine(),
                                                c.getSeverity().name(),
                                                c.getCategory().name(),
                                                c.getBody(),
                                                c.isSupportedByFailingTest()))
                        .toList(),
                discardedComments,
                List.copyOf(degradations));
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

    private record Repair(
            List<TestValidationResult> results, BigDecimal spent, long tokensIn, long tokensOut) {}

    private record DiffSource(
            String repo, String baseSha, String headSha, String cloneUrl, String diff) {}
}
