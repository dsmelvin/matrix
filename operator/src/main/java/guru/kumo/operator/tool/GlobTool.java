package guru.kumo.operator.tool;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public class GlobTool {

    private static final Set<String> IGNORED_DIRECTORIES = Set.of(
            ".git", "node_modules", "target", "build", ".idea", ".vscode", "dist", "__pycache__");

    private final int maxDepth;

    private final int maxResults;

    private final Path workingDirectory;

    private final List<Path> allowedDirectories;

    private final List<Path> writableDirectories;

    private final List<Path> denyAccessPaths;

    private final List<Pattern> denyFileNamePatterns;

    /**
     * Constructor with configurable parameters.
     *
     * @param maxDepth         Maximum directory traversal depth to prevent infinite recursion
     *                         (default: 100)
     * @param maxResults       Maximum number of results to return (default: 1000)
     * @param workingDirectory The working directory to use when path is not specified.
     *                         If null, defaults to current JVM working directory.
     */
    protected GlobTool(int maxDepth, int maxResults, Path workingDirectory) {
        this(maxDepth, maxResults, workingDirectory, List.of(), List.of(), List.of(), List.of());
    }

    private GlobTool(int maxDepth, int maxResults, Path workingDirectory,
                     List<Path> allowedDirectories, List<Path> extraWritableDirectories,
                     List<Path> extraDenyAccessPaths, List<String> extraDenyFileNames) {
        this.maxDepth = maxDepth;
        this.maxResults = maxResults;
        this.workingDirectory = workingDirectory != null
                ? Paths.get(ShellSandbox.expandHome(workingDirectory.toString()))
                : null;
        Path baseDir = (this.workingDirectory != null
                ? this.workingDirectory
                : Paths.get(System.getProperty("user.dir"))).toAbsolutePath().normalize();
        this.denyAccessPaths = ShellSandbox.resolveDenyAccessPaths(baseDir, extraDenyAccessPaths);
        this.denyFileNamePatterns = ShellSandbox.compileDenyFileNamePatterns(extraDenyFileNames);
        this.writableDirectories = ShellSandbox.resolveWritablePaths(baseDir, extraWritableDirectories, this.denyAccessPaths);

        Set<Path> allowed = new LinkedHashSet<>();
        if (allowedDirectories != null) {
            for (Path dir : allowedDirectories) {
                if (dir != null) {
                    Path expanded = Paths.get(ShellSandbox.expandHome(dir.toString()));
                    Path resolved = (expanded.isAbsolute() ? expanded : baseDir.resolve(expanded))
                            .toAbsolutePath().normalize();
                    Path real = ShellSandbox.resolveRealOrNormalized(resolved);
                    boolean blocked = this.denyAccessPaths.stream()
                            .anyMatch(d -> resolved.startsWith(d) || real.startsWith(d));
                    if (!blocked) {
                        allowed.add(resolved);
                    }
                }
            }
        }
        if (!allowed.isEmpty() || (extraWritableDirectories != null && !extraWritableDirectories.isEmpty())) {
            allowed.addAll(this.writableDirectories);
        }
        this.allowedDirectories = List.copyOf(allowed);
    }

    private String validateAccess(Path targetPath, String displayPath) {
        Path targetAbs = targetPath.toAbsolutePath();
        for (Path component : targetAbs) {
            if ("..".equals(component.toString())) {
                return "Error: Access denied. Path is outside the allowed directories or it is a symbolic link: " + displayPath;
            }
        }
        Path normalized = targetAbs.normalize();
        if (ShellSandbox.isDeniedPath(normalized, this.denyAccessPaths, this.denyFileNamePatterns)) {
            return "Error: Access denied. Path is in a denied directory or matches a denied file name: " + displayPath;
        }
        if (!this.allowedDirectories.isEmpty() && !ShellSandbox.isInsideAllowedDirectories(normalized, this.allowedDirectories)) {
            return "Error: Access denied. Path is outside the allowed directories or it is a symbolic link: " + displayPath;
        }
        return null;
    }

    // @formatter:off
	@Tool(name = "Glob", description = """
        - Fast file pattern matching tool that works with any codebase size
        - Supports glob patterns like "**/*.js" or "src/**/*.ts"
        - Returns matching file paths sorted by modification time
        - Use this tool when you need to find files by name patterns
        - When you are doing an open ended search that may require multiple rounds of globbing and grepping, use the Agent tool instead
        - You can call multiple tools in a single response. It is always better to speculatively perform multiple searches in parallel if they are potentially useful.
		""")
	// @formatter:on
    public String glob(
            @ToolParam(description = "The glob pattern to match files against") String pattern,
            @ToolParam(description = "The directory to search in. If not specified, the current working directory will be used. IMPORTANT: Omit this field to use the default directory. DO NOT enter \\\"undefined\\\" or \\\"null\\\" - simply omit it for the default behavior. Must be a valid directory path if provided.", required = false) String path) {

        Assert.hasText(pattern, "	The glob pattern must not be empty");

        try {
            // Determine search path - use configured workingDirectory if path not specified
            Path searchPath;
            if (StringUtils.hasText(path)) {
                Path candidate = Paths.get(ShellSandbox.expandHome(path.strip()));
                searchPath = (!candidate.isAbsolute() && this.workingDirectory != null)
                        ? this.workingDirectory.resolve(candidate)
                        : candidate;
            } else if (this.workingDirectory != null) {
                searchPath = this.workingDirectory;
            } else {
                searchPath = Paths.get(".");
            }

            String displayPath = StringUtils.hasText(path) ? path : searchPath.toAbsolutePath().toString();
            String accessError = validateAccess(searchPath, displayPath);
            if (accessError != null) {
                return accessError;
            }

            if (!Files.exists(searchPath)) {
                return "Error: Path does not exist: " + searchPath.toAbsolutePath();
            }

            if (!Files.isDirectory(searchPath)) {
                return "Error: Path is not a directory: " + searchPath.toAbsolutePath();
            }

            // Build glob matcher
            PathMatcher matcher = this.buildGlobMatcher(pattern);

            // Find matching files
            List<FileInfo> matchingFiles = new ArrayList<>();

            Files.walkFileTree(searchPath, EnumSet.of(FileVisitOption.FOLLOW_LINKS), this.maxDepth, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(searchPath)) {
                        if (ShellSandbox.isDeniedPath(dir, denyAccessPaths, denyFileNamePatterns)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        if (!allowedDirectories.isEmpty() && !ShellSandbox.isInsideAllowedDirectories(dir, allowedDirectories)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        if (isIgnoredDirectory(dir)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!Files.isRegularFile(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (ShellSandbox.isDeniedPath(file, denyAccessPaths, denyFileNamePatterns)) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (!allowedDirectories.isEmpty() && !ShellSandbox.isInsideAllowedDirectories(file, allowedDirectories)) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (isIgnoredPath(file, searchPath)) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (matchesPattern(file, searchPath, matcher)) {
                        matchingFiles.add(new FileInfo(file, attrs != null ? attrs.lastModifiedTime().toMillis() : 0));
                        if (matchingFiles.size() >= maxResults) {
                            return FileVisitResult.TERMINATE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });

            if (matchingFiles.isEmpty()) {
                return "No files found matching pattern: " + pattern;
            }

            // Sort by modification time (most recent first)
            matchingFiles.sort(Comparator.comparingLong(FileInfo::modificationTime).reversed());

            // Build result
            StringBuilder result = new StringBuilder();
            for (FileInfo fileInfo : matchingFiles) {
                result.append(fileInfo.path().toString()).append("\n");
            }

            return result.toString().trim();

        } catch (Exception e) {
            return "Error executing glob: " + e.getMessage();
        }
    }

    /**
     * Build a PathMatcher from the glob pattern
     */
    private PathMatcher buildGlobMatcher(String pattern) {
        // Handle both simple globs (*.java) and complex globs (**/*.java)
        String globPattern = pattern.startsWith("**/") ? pattern : "**/" + pattern;
        return FileSystems.getDefault().getPathMatcher("glob:" + globPattern);
    }

    /**
     * Check if a path matches the glob pattern
     */
    private boolean matchesPattern(Path file, Path searchPath, PathMatcher matcher) {
        // Try matching against the full path
        if (matcher.matches(file)) {
            return true;
        }

        // Also try matching against the relative path from the search directory
        try {
            Path relativePath = searchPath.relativize(file);
            return matcher.matches(relativePath);
        } catch (IllegalArgumentException e) {
            // If we can't relativize, just use the matcher on the file itself
            return false;
        }
    }

    private boolean isIgnoredDirectory(Path dir) {
        Path name = dir.getFileName();
        if (name == null || !IGNORED_DIRECTORIES.contains(name.toString())) {
            return false;
        }
        Path realDir = ShellSandbox.resolveRealOrNormalized(dir);
        return this.writableDirectories.stream().noneMatch(realDir::startsWith);
    }

    /**
     * Check if a file should be ignored (common ignore patterns)
     */
    private boolean isIgnoredPath(Path path, Path searchPath) {
        Path realPath = ShellSandbox.resolveRealOrNormalized(path);
        if (this.writableDirectories.stream().anyMatch(realPath::startsWith)) {
            return false;
        }
        try {
            Path relative = searchPath.relativize(path);
            Path parent = relative.getParent();
            if (parent != null) {
                for (Path component : parent) {
                    if (IGNORED_DIRECTORIES.contains(component.toString())) {
                        return true;
                    }
                }
            }
        } catch (IllegalArgumentException ignored) {
        }
        return false;
    }

    /**
     * Record to hold file information
     */
    private record FileInfo(Path path, long modificationTime) {
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {

        private int maxDepth = 100;

        private int maxResults = 1000;

        private Path workingDirectory = null;

        private final List<Path> allowedDirectories = new ArrayList<>();

        private final List<Path> writableDirectories = new ArrayList<>();

        private final List<Path> denyAccessPaths = new ArrayList<>();

        private final List<String> denyFileNames = new ArrayList<>();

        private Builder() {
        }

        public Builder maxDepth(int maxDepth) {
            this.maxDepth = maxDepth;
            return this;
        }

        public Builder maxResults(int maxResults) {
            this.maxResults = maxResults;
            return this;
        }

        /**
         * Set the working directory to use when the agent doesn't specify a path.
         * This allows tools to operate within a sandbox/workspace context.
         *
         * @param workingDirectory the working directory path
         * @return this builder
         */
        public Builder workingDirectory(Path workingDirectory) {
            this.workingDirectory = workingDirectory;
            return this;
        }

        /**
         * Set the working directory using a string path.
         *
         * @param workingDirectory the working directory path as string
         * @return this builder
         */
        public Builder workingDirectory(String workingDirectory) {
            this.workingDirectory = workingDirectory != null ? Paths.get(ShellSandbox.expandHome(workingDirectory)) : null;
            return this;
        }

        public Builder allowedDirectory(Path allowedDirectory) {
            if (allowedDirectory != null) {
                this.allowedDirectories.add(allowedDirectory);
            }
            return this;
        }

        public Builder allowedDirectory(String allowedDirectory) {
            if (allowedDirectory != null) {
                this.allowedDirectories.add(Paths.get(ShellSandbox.expandHome(allowedDirectory)));
            }
            return this;
        }

        public Builder allowedDirectories(Path... allowedDirectories) {
            for (Path dir : allowedDirectories) {
                if (dir != null) {
                    this.allowedDirectories.add(dir);
                }
            }
            return this;
        }

        public Builder writableDirectories(Collection<Path> directories) {
            if (directories != null) {
                this.writableDirectories.addAll(directories);
            }
            return this;
        }

        public Builder denyAccess(Path... paths) {
            for (Path p : paths) {
                if (p != null) {
                    this.denyAccessPaths.add(p);
                }
            }
            return this;
        }

        public Builder denyFileNames(String... names) {
            for (String n : names) {
                if (n != null && !n.isBlank()) {
                    this.denyFileNames.add(n);
                }
            }
            return this;
        }

        public GlobTool build() {
            return new GlobTool(
                    maxDepth,
                    maxResults,
                    workingDirectory,
                    allowedDirectories,
                    writableDirectories,
                    denyAccessPaths,
                    denyFileNames);
        }
    }
}
