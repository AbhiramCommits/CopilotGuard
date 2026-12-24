package com.copilotguard.validation;

import com.copilotguard.llm.GeneratedTestFile;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * @param changedClasses fully qualified names of the production classes that the diff changes
 */
public record ValidationRequest(
        Path workspaceDir, List<GeneratedTestFile> tests, Set<String> changedClasses) {}
