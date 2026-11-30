package org.tvshell.iptvnator.desktop;

import org.tvshell.iptvnator.backend.ShellSite;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** The bundled web app, read from the folder that ships with the installer. */
final class FileAssetSource implements ShellSite.AssetSource {

    private final Path root;

    FileAssetSource(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    @Override
    public byte[] read(String relativePath) throws IOException {
        Path file = root.resolve(relativePath).normalize();
        if (!file.startsWith(root) || !Files.isRegularFile(file)) return null;
        return Files.readAllBytes(file);
    }
}
