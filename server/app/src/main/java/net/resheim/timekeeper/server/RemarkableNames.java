package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.VaultCollection.*;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Remote display names are data, never vault paths or evidence of identity. */
final class RemarkableNames {
    private RemarkableNames() {}

    static VaultPath destination(VaultIndex index, VaultCollection vault, VaultPath parent, String title,
            boolean folder, UUID remote, UUID current) {
        String name = title.strip();
        if (!folder && name.toLowerCase(Locale.ROOT).endsWith(".md")) name = name.substring(0, name.length() - 3);
        String suffix = folder ? "" : ".md";
        String alternative = (folder ? "Folder " : "Notebook ") + remote;
        var choices = name.isBlank() ? List.of(alternative)
                : List.of(name, name + " (" + remote.toString().substring(0, 8) + ")", alternative);
        for (var stem : choices) {
            if (stem.isBlank() || stem.startsWith(".")) continue;
            VaultPath path;
            try {
                path = parent.resolve(stem + suffix);
                if (VaultSettings.configurationPath(path) || !folder && !vault.ordinary(path)) continue;
            } catch (ApiFailure invalidName) {
                if (invalidName.status != 400 && invalidName.status != 422) throw invalidName;
                continue;
            }
            var taken = index.at(path, true);
            if (taken == null || id(taken).equals(current)) return path;
        }
        throw ApiFailure.conflict();
    }
}
