package com.copilotguard.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.copilotguard.api.ReviewRequest;
import com.copilotguard.api.ReviewResponse;
import com.copilotguard.audit.AuditService;
import com.copilotguard.audit.PromptRedactor;
import com.copilotguard.config.CopilotGuardProperties;
import com.copilotguard.conventions.ConventionsLoader;
import com.copilotguard.conventions.ConventionsValidator;
import com.copilotguard.cost.CostGuard;
import com.copilotguard.diff.DiffRenderer;
import com.copilotguard.diff.UnifiedDiffParser;
import com.copilotguard.domain.CommentCategory;
import com.copilotguard.domain.GeneratedTestRepository;
import com.copilotguard.domain.ReviewCommentRepository;
import com.copilotguard.domain.ReviewRunRepository;
import com.copilotguard.domain.Severity;
import com.copilotguard.domain.ValidationStatus;
import com.copilotguard.github.GitHubClient;
import com.copilotguard.llm.GeneratedTestFile;
import com.copilotguard.llm.LlmClient;
import com.copilotguard.llm.LlmException;
import com.copilotguard.llm.LlmUsage;
import com.copilotguard.llm.ReviewCommentSuggestion;
import com.copilotguard.llm.ReviewGenerationResult;
import com.copilotguard.llm.TestGenerationResult;
import com.copilotguard.prompt.PromptRenderer;
import com.copilotguard.prompt.PromptTemplateRegistry;
import com.copilotguard.validation.GitHubWorkspaceProvider;
import com.copilotguard.validation.SyntheticWorkspaceProvider;
import com.copilotguard.validation.TestValidationResult;
import com.copilotguard.validation.TestValidator;
import com.copilotguard.validation.ValidationRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

class ReviewServiceRepairTest {

    private static final String DIFF =
            "--- a/src/main/java/A.java\n+++ b/src/main/java/A.java\n@@ -1 +1 @@\n-class A {}\n+class A { }\n";
    private static final LlmUsage USAGE = new LlmUsage(100, 10, new BigDecimal("0.01"));

    private final LlmClient llm = mock(LlmClient.class);
    private final TestValidator validator = mock(TestValidator.class);
    private final AuditService audit = mock(AuditService.class);
    private final ReviewRunRepository runs = mock(ReviewRunRepository.class);
    private final GeneratedTestRepository tests = mock(GeneratedTestRepository.class);
    private final ReviewCommentRepository comments = mock(ReviewCommentRepository.class);
    private ReviewService service;

    @BeforeEach
    void setUp() {
        CopilotGuardProperties properties =
                new CopilotGuardProperties(
                        null,
                        null,
                        null,
                        new CopilotGuardProperties.Validation(
                                "image", Duration.ZERO, Duration.ZERO, 1, 1, "jar", 1),
                        new CopilotGuardProperties.Cost(BigDecimal.ONE));
        when(runs.save(any()))
                .thenAnswer(
                        call -> {
                            org.springframework.test.util.ReflectionTestUtils.setField(
                                    (Object) call.getArgument(0), "id", 1L);
                            return call.getArgument(0);
                        });
        when(tests.save(any())).thenAnswer(call -> call.getArgument(0));
        when(comments.save(any())).thenAnswer(call -> call.getArgument(0));
        when(llm.generateTests(anyString())).thenReturn(generated("broken"));
        when(llm.reviewDiff(anyString()))
                .thenReturn(
                        new ReviewGenerationResult(
                                List.of(
                                        comment(CommentCategory.BUG),
                                        comment(CommentCategory.STYLE)),
                                USAGE,
                                "",
                                "",
                                1,
                                "m"));
        service =
                new ReviewService(
                        runs,
                        tests,
                        comments,
                        new UnifiedDiffParser(),
                        new DiffRenderer(),
                        mock(GitHubClient.class),
                        new ConventionsLoader(),
                        new ConventionsValidator(),
                        new PromptTemplateRegistry(new DefaultResourceLoader()),
                        new PromptRenderer(),
                        llm,
                        new PromptRedactor(),
                        audit,
                        validator,
                        mock(GitHubWorkspaceProvider.class),
                        new SyntheticWorkspaceProvider(),
                        new CostGuard(properties),
                        new SimpleMeterRegistry(),
                        properties);
    }

    private static ReviewCommentSuggestion comment(CommentCategory category) {
        return new ReviewCommentSuggestion(
                "src/main/java/A.java", 1, Severity.MAJOR, category, "body", null);
    }

    private static TestGenerationResult generated(String content) {
        return new TestGenerationResult(
                List.of(new GeneratedTestFile("src/test/java/ATest.java", content)),
                USAGE,
                "",
                "",
                1,
                "m");
    }

    private void validatorAnswers(String content, ValidationStatus status, String detail) {
        when(validator.validate(
                        org.mockito.ArgumentMatchers.argThat(
                                (ValidationRequest request) ->
                                        request != null
                                                && request.tests()
                                                        .get(0)
                                                        .content()
                                                        .equals(content))))
                .thenAnswer(
                        call ->
                                List.of(
                                        new TestValidationResult(
                                                ((ValidationRequest) call.getArgument(0))
                                                        .tests()
                                                        .get(0),
                                                status,
                                                detail)));
    }

    private ReviewResponse review() {
        return service.createReview(
                new ReviewRequest(DIFF, null, null, null, null, false, null, null));
    }

    @Test
    void sendsTheCompilerErrorBackOnceAndKeepsTheRepairedTest() {
        validatorAnswers("broken", ValidationStatus.COMPILE_FAIL, "missing import dev@example.com");
        validatorAnswers("fixed", ValidationStatus.TEST_FAIL, "expected 1 but was 2");
        when(llm.generateTests(contains("missing import [REDACTED:EMAIL:1]")))
                .thenReturn(generated("fixed"));

        ReviewResponse response = review();

        ReviewResponse.TestSummary test = response.generatedTests().get(0);
        assertThat(test.validationStatus()).isEqualTo("TEST_FAIL");
        assertThat(test.content()).isEqualTo("fixed");
        assertThat(test.accepted()).isFalse();
        assertThat(response.tokenInput()).isEqualTo(300);
        assertThat(response.costUsd()).isEqualByComparingTo("0.03");
        verify(audit, times(3))
                .record(
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        org.mockito.ArgumentMatchers.anyLong(),
                        any(),
                        any());
        // Only the bug comment is something that a failing test can support.
        assertThat(response.comments())
                .extracting(ReviewResponse.CommentSummary::supportedByFailingTest)
                .startsWith(true, false);
    }

    @Test
    void keepsTheFirstResultWhenTheRepairCallFails() {
        validatorAnswers("broken", ValidationStatus.COMPILE_FAIL, "missing import");
        when(llm.generateTests(contains("missing import"))).thenThrow(new LlmException("down"));

        ReviewResponse response = review();

        assertThat(response.generatedTests().get(0).validationStatus()).isEqualTo("COMPILE_FAIL");
        assertThat(response.status()).isEqualTo("PARTIAL");
        assertThat(response.comments())
                .noneMatch(ReviewResponse.CommentSummary::supportedByFailingTest);
    }

    @Test
    void doesNotRepairTestsThatCompile() {
        validatorAnswers("broken", ValidationStatus.TEST_FAIL, "expected 1 but was 2");

        review();

        verify(llm, times(1)).generateTests(anyString());
    }
}
