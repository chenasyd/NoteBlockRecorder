package org.tanberg.noteblockrecorder.command;

import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.tanberg.noteblockrecorder.NoteBlockRecorder;
import org.tanberg.noteblockrecorder.converter.NoteBlockConverter;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Level;

/**
 * Command for converting saved JSON recordings to Open Note Block Studio (.nbs) format.
 * <p>
 * Syntax:
 * <ul>
 *     <li>/convert [name] — Convert a single recording to .nbs
 *     <li>/convert all — Convert all recordings in the songs folder
 * </ul>
 */
public class NoteBlockConvertCommand implements CommandExecutor {

    private final NoteBlockRecorder plugin;
    private final File folder;

    public NoteBlockConvertCommand(NoteBlockRecorder plugin) {
        this.plugin = plugin;
        this.folder = new File(plugin.getDataFolder(), "songs");

        // Redirect converter warnings to the plugin logger
        NoteBlockConverter.setWarningConsumer(
            msg -> plugin.getLogger().log(Level.WARNING, "[Converter] " + msg));
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            sender.sendMessage(ChatColor.RED + "Usage: /convert <name> or /convert all");
            return false;
        }

        String arg = args[0];
        if (arg.equalsIgnoreCase("all")) {
            return convertAll(sender);
        }

        return convertSingle(sender, arg);
    }

    private boolean convertSingle(CommandSender sender, String name) {
        File jsonFile = new File(folder, name + ".json");
        if (!jsonFile.exists()) {
            sender.sendMessage(ChatColor.RED + "No recording named \"" + name + "\" found!");
            return false;
        }

        File nbsFile = new File(folder, name + ".nbs");
        Path jsonPath = jsonFile.toPath();
        Path nbsPath = nbsFile.toPath();

        try {
            String stats = NoteBlockConverter.convertFile(jsonPath, nbsPath);
            sender.sendMessage(ChatColor.GREEN + "Converted \"" + name + "\" successfully!");
            sender.sendMessage(ChatColor.GRAY + stats.trim());
        } catch (Exception e) {
            sender.sendMessage(ChatColor.RED + "Conversion failed: " + e.getMessage());
            plugin.getLogger().warning("Convert error for \"" + name + "\": " + e.getMessage());
            return false;
        }

        return true;
    }

    private boolean convertAll(CommandSender sender) {
        if (!folder.exists() || !folder.isDirectory()) {
            sender.sendMessage(ChatColor.RED + "Songs folder does not exist yet!");
            return false;
        }

        File[] jsonFiles = folder.listFiles((dir, fname) -> fname.endsWith(".json"));
        if (jsonFiles == null || jsonFiles.length == 0) {
            sender.sendMessage(ChatColor.RED + "No JSON recordings found in the songs folder!");
            return false;
        }

        sender.sendMessage(ChatColor.YELLOW + "Converting " + jsonFiles.length
            + " recording(s)...");

        // Ensure songs directory exists before batch converting
        folder.mkdirs();

        List<NoteBlockConverter.ConvertResult> results =
            NoteBlockConverter.batchConvert(folder.toPath());

        int ok = 0, fail = 0;
        for (NoteBlockConverter.ConvertResult r : results) {
            if (r.success) {
                ok++;
                sender.sendMessage(ChatColor.GRAY + "  ✓ " + r.fileName);
            } else {
                fail++;
                sender.sendMessage(ChatColor.RED + "  ✗ " + r.fileName + ": " + r.error);
                plugin.getLogger().warning(
                    "Convert failed: " + r.fileName + " — " + r.error);
            }
        }

        sender.sendMessage(ChatColor.GREEN + "Done: " + ok + " converted" +
            (fail > 0 ? ChatColor.RED + ", " + fail + " failed" : ""));
        return true;
    }
}
