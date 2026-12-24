package com.copilotguard.api;

import com.copilotguard.validation.SourceFiles;
import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import java.util.Map;
import org.springframework.util.StringUtils;

@Schema(
        description =
                "Request for a review run: either a raw unified diff or a GitHub PR reference")
public record ReviewRequest(
        @Schema(
                        description = "Raw unified diff text",
                        example = "diff --git a/A.java b/A.java\n@@ -1 +1 @@\n-x\n+y")
                String diff,
        @Schema(description = "Repository owner for the GitHub path", example = "acme")
                String owner,
        @Schema(description = "Repository name for the GitHub path", example = "widgets")
                String repo,
        @Schema(description = "Pull request number for the GitHub path", example = "7")
                Integer prNumber,
        @Schema(
                        description = "Inline copilotguard.yml conventions (YAML)",
                        example = "bannedApis:\n  - \"System\\.exit\"\n")
                String conventions,
        @Schema(
                        description =
                                "Send redacted content even when blocker-class secrets are found",
                        example = "false")
                boolean allowRedactedSend,
        @Schema(description = "Test-generation prompt template id", example = "generate_tests")
                String testPromptTemplateId,
        @Schema(description = "Review prompt template id", example = "review_diff_cot")
                String reviewPromptTemplateId,
        @Schema(
                        description =
                                "Full content of the changed files after the change, by path. Only with"
                                        + " 'diff': without it the generated tests have no code to compile"
                                        + " against and none can be accepted")
                Map<String, String> sourceFiles) {

    public ReviewRequest {
        sourceFiles = sourceFiles == null ? Map.of() : Map.copyOf(sourceFiles);
    }

    /** A request without source files. */
    public ReviewRequest(
            String diff,
            String owner,
            String repo,
            Integer prNumber,
            String conventions,
            boolean allowRedactedSend,
            String testPromptTemplateId,
            String reviewPromptTemplateId) {
        this(
                diff,
                owner,
                repo,
                prNumber,
                conventions,
                allowRedactedSend,
                testPromptTemplateId,
                reviewPromptTemplateId,
                Map.of());
    }

    @AssertTrue(message = "'sourceFiles' needs 'diff', relative paths and at most 200 files")
    @JsonIgnore
    public boolean isSourceFilesValid() {
        return sourceFiles.isEmpty()
                || (StringUtils.hasText(diff)
                        && sourceFiles.size() <= 200
                        && sourceFiles.keySet().stream().allMatch(SourceFiles::isSafePath));
    }

    @AssertTrue(message = "provide either 'diff' or {owner, repo, prNumber}")
    @JsonIgnore
    public boolean isSourceValid() {
        boolean hasDiff = StringUtils.hasText(diff);
        boolean hasPr = StringUtils.hasText(owner) && StringUtils.hasText(repo) && prNumber != null;
        return hasDiff ^ hasPr;
    }
}
