package net.gasharaujo.dedicatedlan;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.jar.JarFile;
import java.util.stream.Stream;

final class DedicatedFiles {
    private static final List<String> SERVER_CONFIG = List.of("config", "defaultconfigs", "kubejs", "scripts",
            "global_packs", "openloader");
    private static final Set<String> LIBRARY_TYPES = Set.of("LIBRARY", "GAMELIBRARY", "LANGPROVIDER");

    private DedicatedFiles() {}

    static void stage(Path instance, Path directory, List<ModJar> mods, Set<String> excluded) throws IOException {
        Path target = directory.resolve("mods");
        Files.createDirectories(target);
        Set<String> installed = new HashSet<>();
        Set<String> discovered = new HashSet<>();
        for (ModJar mod : mods) {
            String filename = mod.path().getFileName().toString();
            discovered.add(filename);
            if (!mod.ids().contains(DedicatedLan.ID)
                    && (mod.clientOnly() || excluded.contains(filename) || mod.ids().stream().anyMatch(excluded::contains))) {
                continue;
            }
            copyMod(target, installed, mod.path());
        }
        if (mods.stream().noneMatch(mod -> mod.ids().contains(DedicatedLan.ID))) {
            throw new IOException("The Dedicated on Lan mod JAR is missing from the instance mods folder");
        }
        Path extras = directory.resolve("server-mods");
        Files.createDirectories(extras);
        try (Stream<Path> files = Files.list(extras)) {
            for (Path file : files.filter(path -> Files.isRegularFile(path) && isJar(path)).toList()) {
                copyMod(target, installed, file);
            }
        }
        copyLoaderLibraries(instance.resolve("mods"), target, discovered, installed, excluded);
        try (Stream<Path> files = Files.list(target)) {
            for (Path file : files.filter(path -> isJar(path) && Files.isRegularFile(path)).toList()) {
                if (!installed.contains(file.getFileName().toString())) {
                    Files.delete(file);
                }
            }
        }

        for (String name : SERVER_CONFIG) {
            Path source = instance.resolve(name);
            if (!Files.isDirectory(source)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(source)) {
                for (Path file : files.filter(path -> Files.isRegularFile(path) && !Files.isSymbolicLink(path)).toList()) {
                    Path relative = source.relativize(file);
                    if (name.equals("config") && relative.toString().equals("gashs_dedicated_on_lan.properties")) {
                        continue;
                    }
                    Path destination = directory.resolve(name).resolve(relative);
                    if (Files.notExists(destination)) {
                        Files.createDirectories(destination.getParent());
                        Files.copy(file, destination);
                    }
                }
            }
        }
    }

    private static void copyLoaderLibraries(Path source, Path target, Set<String> discovered, Set<String> installed,
            Set<String> excluded) throws IOException {
        if (!Files.isDirectory(source)) {
            return;
        }
        // The mod list can report nested mods without reporting the library JAR that contains them.
        try (Stream<Path> files = Files.list(source)) {
            for (Path file : files.filter(path -> Files.isRegularFile(path) && isJar(path)).toList()) {
                String name = file.getFileName().toString();
                if (!discovered.contains(name) && !installed.contains(name) && !excluded.contains(name)
                        && isLoaderLibrary(file)) {
                    copyMod(target, installed, file);
                }
            }
        }
    }

    private static boolean isLoaderLibrary(Path file) {
        try (JarFile jar = new JarFile(file.toFile(), false)) {
            var manifest = jar.getManifest();
            String type = manifest == null ? null : manifest.getMainAttributes().getValue("FMLModType");
            return type != null && LIBRARY_TYPES.contains(type);
        } catch (IOException invalidJar) {
            DedicatedLan.LOG.debug("Could not inspect the manifest of {}", file, invalidJar);
            return false;
        }
    }

    static void configure(Path directory, DedicatedSession.World world, int port) throws IOException {
        Path file = directory.resolve("server.properties");
        Properties values = Settings.read(file);
        values.putIfAbsent("online-mode", "true");
        values.putIfAbsent("white-list", "false");
        values.setProperty("server-ip", "");
        values.setProperty("server-port", Integer.toString(port));
        values.setProperty("motd", DedicatedLan.lanName(world.name()));
        values.setProperty("difficulty", world.difficulty());
        values.setProperty("gamemode", world.gameMode());
        values.setProperty("hardcore", Boolean.toString(world.hardcore()));
        values.setProperty("force-gamemode", "false");
        values.setProperty("pause-when-empty-seconds", "0");
        Settings.write(file, values);
        Files.writeString(directory.resolve("eula.txt"), "eula=true\n");
        boolean online = Boolean.parseBoolean(values.getProperty("online-mode"));
        UUID host = online ? world.hostId() : UUID.nameUUIDFromBytes(
                ("OfflinePlayer:" + world.hostName()).getBytes(StandardCharsets.UTF_8));
        JsonObject profile = new JsonObject();
        profile.addProperty("uuid", host.toString());
        profile.addProperty("name", world.hostName());
        if (Boolean.parseBoolean(values.getProperty("white-list"))) {
            allowHost(directory.resolve("whitelist.json"), profile, host);
        }
        configureOperator(directory.resolve("ops.json"), profile, host, world.commands());
    }

    static void changePort(Path directory, int port) throws IOException {
        Path file = directory.resolve("server.properties");
        Properties values = Settings.read(file);
        values.setProperty("server-port", Integer.toString(port));
        Settings.write(file, values);
    }

    private static void allowHost(Path file, JsonObject profile, UUID host) throws IOException {
        JsonArray whitelist = readPlayers(file);
        for (JsonElement entry : whitelist) {
            if (matchesPlayer(entry, host)) {
                return;
            }
        }
        whitelist.add(profile);
        writePlayers(file, whitelist);
    }

    private static void configureOperator(Path file, JsonObject profile, UUID host, boolean commands) throws IOException {
        JsonArray ops = readPlayers(file);
        // The saved world's command setting controls the host's privileges for this session.
        for (int index = ops.size() - 1; index >= 0; index--) {
            if (matchesPlayer(ops.get(index), host)) {
                ops.remove(index);
            }
        }
        if (commands) {
            JsonObject op = profile.deepCopy();
            op.addProperty("level", 4);
            op.addProperty("bypassesPlayerLimit", false);
            ops.add(op);
        }
        writePlayers(file, ops);
    }

    private static boolean matchesPlayer(JsonElement entry, UUID host) {
        if (!entry.isJsonObject()) {
            return false;
        }
        JsonElement id = entry.getAsJsonObject().get("uuid");
        return id != null && id.isJsonPrimitive() && host.toString().equalsIgnoreCase(id.getAsString());
    }

    private static JsonArray readPlayers(Path file) throws IOException {
        if (Files.isRegularFile(file)) {
            try (Reader reader = Files.newBufferedReader(file)) {
                JsonElement stored = JsonParser.parseReader(reader);
                if (stored.isJsonArray()) {
                    return stored.getAsJsonArray();
                }
            }
        }
        return new JsonArray();
    }

    private static void writePlayers(Path file, JsonArray players) throws IOException {
        try (Writer writer = Files.newBufferedWriter(file)) {
            new GsonBuilder().setPrettyPrinting().create().toJson(players, writer);
        }
    }

    private static void copyMod(Path target, Set<String> installed, Path source) throws IOException {
        String name = source.getFileName().toString();
        if (!installed.add(name)) {
            throw new IOException("Multiple server mods are named " + name);
        }
        Path dest = target.resolve(name);
        if (Files.isRegularFile(dest) && Files.mismatch(source, dest) == -1) {
            return;
        }
        Path temp = Files.createTempFile(target, "mod-", ".part");
        try {
            Files.copy(source, temp, StandardCopyOption.REPLACE_EXISTING);
            Files.move(temp, dest, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static boolean isJar(Path path) {
        return path.getFileName().toString().endsWith(".jar");
    }

    record ModJar(Path path, Set<String> ids, boolean clientOnly) {}
}
