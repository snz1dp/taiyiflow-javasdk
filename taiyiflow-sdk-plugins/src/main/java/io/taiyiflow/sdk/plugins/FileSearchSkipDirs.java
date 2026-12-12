package io.taiyiflow.sdk.plugins;

import java.util.Set;

/**
 * Heavy directories that file search and traversal skip by default (mirrors Electron
 * FILE_SEARCH_SKIP_DIRS and the CLI file_search_exclude_dirs default).
 */
public final class FileSearchSkipDirs {

    /** Matched against directory names; glob-style entries only take effect in shell grep. */
    public static final Set<String> DEFAULT = Set.of(
            ".git", ".svn", ".hg",
            "node_modules", "vendor", "bower_components", ".pnpm-store",
            "venv", ".venv", "env", "__pypackages__", ".bundle", "Pods",
            "dist", "build", "out", "target", "bin", "obj",
            ".next", ".nuxt", ".output", ".turbo", ".quasar",
            ".idea", ".vscode", ".vs", ".eclipse", ".settings",
            ".cache", "__pycache__", ".parcel-cache", ".pytest_cache",
            ".mypy_cache", ".ruff_cache", ".tox", ".nox",
            "tmp", "temp", ".tmp",
            "coverage", ".nyc_output", "htmlcov",
            ".docker", ".terraform", ".serverless",
            ".DS_Store", "Thumbs.db", "desktop.ini",
            ".gradle", ".m2",
            ".cocoapods",
            ".dart_tool", ".pub-cache",
            ".angular", ".svelte-kit", ".astro",
            ".snz1dp",
            ".eggs", "*.egg-info",
            ".gotestcache",
            ".tap");

    private FileSearchSkipDirs() {
    }
}
