package com.copilotguard.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.copilotguard.diff.FilePatch;
import com.copilotguard.diff.UnifiedDiffParser;
import com.copilotguard.domain.CommentCategory;
import com.copilotguard.domain.Severity;
import com.copilotguard.llm.ReviewCommentSuggestion;
import java.util.List;
import org.junit.jupiter.api.Test;

class CommentGroundingTest {

    private static final List<FilePatch> PATCHES =
            new UnifiedDiffParser()
                    .parse(
                            String.join(
                                    "\n",
                                    "--- a/src/A.java",
                                    "+++ b/src/A.java",
                                    "@@ -10,1 +10,2 @@",
                                    " int a;",
                                    "+int b;"));

    private static ReviewCommentSuggestion comment(String file, Integer line) {
        return new ReviewCommentSuggestion(
                file, line, Severity.MAJOR, CommentCategory.BUG, "body", null);
    }

    @Test
    void keepsCommentsOnTheDiffAndDropsOtherFiles() {
        CommentGrounding.Result result =
                CommentGrounding.check(
                        List.of(
                                comment("src/A.java", 11),
                                comment("A.java", 10),
                                comment("src/A.java", 99),
                                comment("src/Invented.java", 1)),
                        PATCHES);

        assertThat(result.kept())
                .extracting(ReviewCommentSuggestion::file)
                .containsOnly("src/A.java");
        // The third comment keeps its text but not a line that the diff does not have.
        assertThat(result.kept())
                .extracting(ReviewCommentSuggestion::line)
                .containsExactly(11, 10, null);
        assertThat(result.discarded()).containsExactly("file not in the diff: src/Invented.java");
    }
}
