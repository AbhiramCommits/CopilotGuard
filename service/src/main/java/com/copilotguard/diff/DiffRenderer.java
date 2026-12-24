package com.copilotguard.diff;

import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Component;

@Component
public class DiffRenderer {

    public String render(List<FilePatch> patches) {
        return render(patches, false);
    }

    /** Same diff with the new line number in front of each line, so a model need not count. */
    public String renderNumbered(List<FilePatch> patches) {
        return render(patches, true);
    }

    private String render(List<FilePatch> patches, boolean numbered) {
        StringBuilder sb = new StringBuilder();
        for (FilePatch patch : patches) {
            String path =
                    patch.newPath() != null && !"/dev/null".equals(patch.newPath())
                            ? patch.newPath()
                            : patch.oldPath();
            sb.append("### ").append(path).append('\n');
            for (Hunk hunk : patch.hunks()) {
                sb.append(
                        String.format(
                                Locale.ROOT,
                                "@@ -%d,%d +%d,%d @@%n",
                                hunk.oldStart(),
                                hunk.oldCount(),
                                hunk.newStart(),
                                hunk.newCount()));
                for (HunkLine line : hunk.lines()) {
                    char prefix =
                            switch (line.type()) {
                                case ADD -> '+';
                                case REMOVE -> '-';
                                case CONTEXT -> ' ';
                            };
                    if (numbered) {
                        sb.append(
                                line.newLine() == null
                                        ? "     "
                                        : String.format(Locale.ROOT, "%4d ", line.newLine()));
                    }
                    sb.append(prefix).append(line.content()).append('\n');
                }
            }
        }
        return sb.toString();
    }
}
