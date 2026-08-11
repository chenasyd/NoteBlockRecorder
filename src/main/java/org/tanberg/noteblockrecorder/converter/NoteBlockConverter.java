package org.tanberg.noteblockrecorder.converter;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;

/**
 * Converts NoteBlockRecorder JSON recordings to Open Note Block Studio (.nbs) format.
 *
 * <h3>NBS Binary Format (Version 5)</h3>
 * The NBS format stores notes using delta encoding for both ticks and layers.
 * See <a href="https://github.com/OpenNBS/OpenNoteBlockStudio">OpenNBS</a> for details.
 *
 * <h3>Key mappings</h3>
 * <ul>
 *   <li>Bukkit Instrument → NBS instrument index (NBS order differs from Bukkit enum ordinals)</li>
 *   <li>Bukkit Note (internal id 0–24, F#3–F#5) → NBS key (33–57)</li>
 * </ul>
 *
 * <h3>Usage</h3>
 * <pre>
 *   # Single file
 *   java -cp noteblockrecorder.jar org.tanberg.noteblockrecorder.converter.NoteBlockConverter song.json
 *
 *   # Specify output
 *   java -cp ... NoteBlockConverter song.json output.nbs
 *
 *   # Batch convert directory
 *   java -cp ... NoteBlockConverter --dir plugins/NoteBlockRecorder/songs/
 * </pre>
 */
public class NoteBlockConverter {

    private static final byte NBS_VERSION = 5;
    private static final byte FIRST_CUSTOM_INDEX = 16;

    /**
     * Bukkit {@code Instrument} enum name → NBS instrument index.
     * <p>
     * NBS stores instruments in its own fixed order, which does NOT match the Bukkit
     * {@code Instrument} ordinal values:
     * <pre>
     *    NBS 0  = Harp              → PIANO
     *    NBS 1  = Double Bass       → BASS_GUITAR
     *    NBS 2  = Bass Drum         → BASS_DRUM
     *    NBS 3  = Snare Drum        → SNARE_DRUM
     *    NBS 4  = Click             → STICKS
     *    NBS 5  = Guitar            → GUITAR
     *    NBS 6  = Flute             → FLUTE
     *    NBS 7  = Bell              → BELL
     *    NBS 8  = Chime             → CHIME
     *    NBS 9  = Xylophone         → XYLOPHONE
     *    NBS 10 = Iron Xylophone    → IRON_XYLOPHONE
     *    NBS 11 = Cow Bell          → COW_BELL
     *    NBS 12 = Didgeridoo        → DIDGERIDOO
     *    NBS 13 = Bit               → BIT
     *    NBS 14 = Banjo             → BANJO
     *    NBS 15 = Pling             → PLING
     * </pre>
     */
    private static final Map<String, Integer> BUKKIT_TO_NBS;

    static {
        Map<String, Integer> map = new LinkedHashMap<>();
        map.put("PIANO",          0);
        map.put("BASS_GUITAR",    1);
        map.put("BASS_DRUM",      2);
        map.put("SNARE_DRUM",     3);
        map.put("STICKS",         4);
        map.put("GUITAR",         5);
        map.put("FLUTE",          6);
        map.put("BELL",           7);
        map.put("CHIME",          8);
        map.put("XYLOPHONE",      9);
        map.put("IRON_XYLOPHONE", 10);
        map.put("COW_BELL",       11);
        map.put("DIDGERIDOO",     12);
        map.put("BIT",            13);
        map.put("BANJO",          14);
        map.put("PLING",          15);
        BUKKIT_TO_NBS = Collections.unmodifiableMap(map);
    }

    // NBS instrument index → human-readable name (for layer naming)
    private static final String[] NBS_INSTRUMENT_NAMES = {
        "Harp", "Double Bass", "Bass Drum", "Snare Drum", "Click",
        "Guitar", "Flute", "Bell", "Chime", "Xylophone",
        "Iron Xylophone", "Cow Bell", "Didgeridoo", "Bit", "Banjo", "Pling"
    };

    // ── Logging ────────────────────────────────────────────────────────────

    /** Callback for warning/error messages. Set by plugin command to redirect to server log. */
    private static Consumer<String> warnConsumer = System.err::println;

    /**
     * Sets the warning callback. Should be called by the plugin during onEnable
     * to redirect warnings from System.err to the plugin logger.
     */
    public static void setWarningConsumer(Consumer<String> consumer) {
        warnConsumer = Objects.requireNonNull(consumer, "consumer must not be null");
    }

    private static void warn(String msg) {
        warnConsumer.accept(msg);
    }

    // ── Data model ────────────────────────────────────────────────────────

    private static class ParsedNote {
        final int tick;          // relative tick from recording start
        final int nbsInstrument; // NBS instrument index (0–15)
        final int nbsKey;        // NBS key (33–57 for Minecraft range)

        ParsedNote(int tick, int nbsInstrument, int nbsKey) {
            this.tick = tick;
            this.nbsInstrument = nbsInstrument;
            this.nbsKey = nbsKey;
        }
    }

    // ── Entry point ───────────────────────────────────────────────────────

    public static void main(String[] args) {
        if (args.length < 1) {
            printUsage();
            System.exit(1);
        }

        String firstArg = args[0];
        if ("--dir".equals(firstArg) || "-d".equals(firstArg)) {
            if (args.length < 2) {
                System.err.println("Error: --dir requires a directory path");
                System.exit(1);
            }
            batchConvertCli(args[1]);
        } else {
            String outputPath = args.length >= 2
                ? args[1]
                : firstArg.replaceAll("\\.json$", "") + ".nbs";
            try {
                String stats = convertFile(Paths.get(firstArg), Paths.get(outputPath));
                System.out.println("Converting: " + firstArg + " → " + outputPath);
                System.out.println(stats);
            } catch (IOException e) {
                System.err.println("Error: " + e.getMessage());
                System.exit(1);
            }
        }
    }

    private static void printUsage() {
        System.out.println("NoteBlockConverter — NoteBlockRecorder JSON → NBS v" + NBS_VERSION);
        System.out.println();
        System.out.println("Usage:");
        System.out.println("  java -cp noteblockrecorder.jar " +
            "org.tanberg.noteblockrecorder.converter.NoteBlockConverter <input.json> [output.nbs]");
        System.out.println("  java -cp noteblockrecorder.jar " +
            "org.tanberg.noteblockrecorder.converter.NoteBlockConverter --dir <songs_directory>");
    }

    // ── CLI batch mode ────────────────────────────────────────────────────

    private static void batchConvertCli(String dirPath) {
        Path dir = Paths.get(dirPath);
        if (!Files.isDirectory(dir)) {
            System.err.println("Error: '" + dirPath + "' is not a directory");
            System.exit(1);
        }

        List<ConvertResult> results = batchConvert(dir);
        int ok = 0, fail = 0;
        for (ConvertResult r : results) {
            if (r.success) {
                System.out.println("  " + r.fileName + " → " + r.stats);
                ok++;
            } else {
                System.err.println("  FAILED: " + r.fileName + " — " + r.error);
                fail++;
            }
        }
        System.out.println("Done: " + ok + " converted, " + fail + " failed.");
    }

    // ── Public API (usable from plugin commands) ──────────────────────────

    /**
     * Result of a single file conversion.
     */
    public static class ConvertResult {
        public final String fileName;
        public final boolean success;
        public final String stats;   // human-readable stats if success
        public final String error;   // error message if failure

        ConvertResult(String fileName, boolean success, String stats, String error) {
            this.fileName = fileName;
            this.success = success;
            this.stats = stats;
            this.error = error;
        }
    }

    /**
     * Convert a single JSON recording to NBS format.
     *
     * @param jsonFile path to the JSON recording file
     * @param nbsFile  path for the output .nbs file
     * @return human-readable statistics string
     * @throws IOException on I/O error or empty/corrupt input
     */
    public static String convertFile(Path jsonFile, Path nbsFile) throws IOException {
        List<ParsedNote> notes = parseNotes(jsonFile.toString());
        if (notes.isEmpty()) {
            throw new IOException("No valid notes found in input file: " + jsonFile.getFileName());
        }

        String songName = jsonFile.getFileName().toString().replaceAll("\\.json$", "");
        byte[] nbsData = buildNbs(songName, notes);
        writeBytes(nbsFile.toString(), nbsData);

        // Build statistics
        Set<Integer> instrumentSet = new TreeSet<>();
        for (ParsedNote n : notes) instrumentSet.add(n.nbsInstrument);
        int maxTick = notes.stream().mapToInt(n -> n.tick).max().orElse(0);

        return "  Notes: " + notes.size()
            + " | Instruments: " + instrumentSet.size()
            + " | Duration: " + maxTick + " ticks"
            + " (~" + String.format("%.1f", maxTick / 20.0) + "s)";
    }

    /**
     * Batch-convert all JSON files in a directory.
     *
     * @param dir the directory containing .json recording files
     * @return list of results, one per .json file found
     */
    public static List<ConvertResult> batchConvert(Path dir) {
        List<ConvertResult> results = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return results;
        }

        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.json")) {
            for (Path jsonFile : stream) {
                String base = jsonFile.getFileName().toString().replaceAll("\\.json$", "");
                Path out = dir.resolve(base + ".nbs");
                try {
                    String stats = convertFile(jsonFile, out);
                    results.add(new ConvertResult(base, true, stats, null));
                } catch (Exception e) {
                    results.add(new ConvertResult(base, false, null, e.getMessage()));
                }
            }
        } catch (IOException e) {
            // If the directory listing itself fails, return what we have
            if (results.isEmpty()) {
                results.add(new ConvertResult("", false, null,
                    "Cannot read directory: " + e.getMessage()));
            }
        }
        return results;
    }

    // ── JSON parsing ──────────────────────────────────────────────────────

    /**
     * Parses the NoteBlockRecorder JSON recording.
     *
     * <p>The JSON structure produced by {@code GSON.toJson(Collection<NoteBlockNote>)} is:
     * <pre>
     *   [
     *     {
     *       "tick": 0,
     *       "instrument": "PIANO",
     *       "note": { "note": 6 }            ← Bukkit Note private byte field
     *     },
     *     ...
     *   ]
     * </pre>
     *
     * <p>Bukkit's {@code Note} class stores the internal note ID (0–24) in a field named
     * {@code note}.  This maps to NBS key {@code 33 + noteId}.
     */
    private static List<ParsedNote> parseNotes(String path) {
        List<ParsedNote> notes = new ArrayList<>();

        try (Reader reader = new InputStreamReader(
                new BufferedInputStream(new FileInputStream(path)), StandardCharsets.UTF_8)) {

            JsonArray array = new Gson().fromJson(reader, JsonArray.class);
            if (array == null) {
                warn("Empty JSON array in: " + path);
                return notes;
            }

            warn("Parsing " + array.size() + " note entries from: " + Paths.get(path).getFileName());

            int skipped = 0;
            int parsed = 0;
            for (JsonElement e : array) {
                JsonObject obj = e.getAsJsonObject();

                int tick = obj.get("tick").getAsInt();
                String instrumentName = obj.get("instrument").getAsString();

                Integer nbsInst = BUKKIT_TO_NBS.get(instrumentName);
                if (nbsInst == null) {
                    warn("Unknown instrument '" + instrumentName + "' at tick " + tick + " — skipped");
                    skipped++;
                    continue;
                }

                // Parse the nested Note object → extract internal note id (0–24)
                int noteId = extractNoteId(obj.getAsJsonObject("note"), tick);
                if (noteId < 0) {
                    skipped++;
                    continue;
                }

                int nbsKey = 33 + noteId;
                nbsKey = Math.max(33, Math.min(57, nbsKey));

                notes.add(new ParsedNote(tick, nbsInst, nbsKey));
                parsed++;
            }

            warn("Parse result: " + parsed + " notes parsed, " + skipped + " skipped");
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to read: " + path, ex);
        }

        return notes;
    }

    /**
     * Extracts the internal Bukkit note id (0–24) from the serialized {@code Note} JSON.
     *
     * <p>Bukkit {@code Note} stores the pitch as {@code private final byte note}.
     * Gson serializes this as field {@code "note"}.  In case the field name differs
     * across API versions, we also try {@code "id"}, and as a last resort accept
     * any single numeric field.
     */
    private static int extractNoteId(JsonObject noteObj, int tick) {
        if (noteObj == null) {
            warn("Null note object at tick " + tick + " — skipped");
            return -1;
        }

        // Try known field names
        for (String name : new String[] {"note", "id"}) {
            if (noteObj.has(name)) {
                return noteObj.get(name).getAsInt();
            }
        }

        // Fallback: if there's exactly one numeric field, use it
        int numericCount = 0;
        int lastNumeric = -1;
        for (String key : noteObj.keySet()) {
            if (noteObj.get(key).isJsonPrimitive() &&
                noteObj.getAsJsonPrimitive(key).isNumber()) {
                numericCount++;
                lastNumeric = noteObj.get(key).getAsInt();
            }
        }
        if (numericCount == 1) {
            return lastNumeric;
        }

        warn("Could not parse note id at tick " + tick +
            " — Note object fields: " + noteObj.keySet());
        return -1;
    }

    // ── NBS binary builder ────────────────────────────────────────────────

    /**
     * Builds a complete NBS v5 binary from parsed notes.
     */
    static byte[] buildNbs(String songName, List<ParsedNote> notes) {

        // ── 1. Group by tick, determine layers ─────────────────────────

        // Determine the set of instruments and their layer assignments
        Map<Integer, Integer> instrumentToLayer = new LinkedHashMap<>();
        for (ParsedNote n : notes) {
            instrumentToLayer.putIfAbsent(n.nbsInstrument, instrumentToLayer.size());
        }
        int layerCount = Math.max(1, instrumentToLayer.size());

        // Per-tick, store at most one note per instrument (layer).
        // Layer-jump = 0 is the NBS "end of tick group" sentinel, so
        // duplicates must be eliminated before emitting.
        //
        // The recording may produce multiple PlayNoteEvent within one
        // tick for the same note block → same instrument, same tick.
        // We keep the latter note (it overwrites in the HashMap).
        TreeMap<Integer, Map<Integer, ParsedNote>> byTick = new TreeMap<>();
        int duplicatesSkipped = 0;
        for (ParsedNote n : notes) {
            int layer = instrumentToLayer.get(n.nbsInstrument);
            Map<Integer, ParsedNote> tickMap =
                byTick.computeIfAbsent(n.tick, k -> new LinkedHashMap<>());
            if (tickMap.containsKey(layer)) {
                // Same instrument fires again at the same tick –
                // overwrite with the newer note
                duplicatesSkipped++;
            }
            tickMap.put(layer, n);
        }

        if (duplicatesSkipped > 0) {
            warn("  Note: " + duplicatesSkipped
                + " duplicate(s) at same tick+instrument — kept last occurrence");
        }

        int maxTick = byTick.isEmpty() ? 0 : byTick.lastKey();

        // ── 2. Build binary buffer ─────────────────────────────────────

        // Pre-calculate the binary size so we can work with a byte[] directly
        ByteArrayBuilder buf = new ByteArrayBuilder();

        // Magic number: 0x0000 (new NBS format indicator)
        buf.writeShort(0);

        // NBS version
        buf.writeByte(NBS_VERSION);

        // First custom instrument index (always 16 = all vanilla)
        buf.writeByte(FIRST_CUSTOM_INDEX);

        // Song length in ticks (enda)
        buf.writeShort(maxTick + 1);

        // Layer count (height)
        buf.writeShort(layerCount);

        // Song metadata (4 × int-prefixed UTF-8 strings)
        buf.writeString(songName);                                     // 1. Song name
        buf.writeString("");                                           // 2. Author
        buf.writeString("");                                           // 3. Original author
        buf.writeString("Converted from NoteBlockRecorder recording"); // 4. Description

        // Tempo (ticks per second * 100; default 10 t/s → 1000)
        buf.writeShort(1000);

        // Deprecated auto-save fields
        buf.writeByte(0);
        buf.writeByte(0);

        // Time signature
        buf.writeByte(4);

        // Work stats (5 × 4 bytes)
        buf.writeInt(0);                         // minutes spent
        buf.writeInt(0);                         // left-clicks
        buf.writeInt(0);                         // right-clicks
        buf.writeInt(notes.size());              // blocks added
        buf.writeInt(0);                         // blocks removed

        // MIDI / Schematic file name
        buf.writeString("");

        // Loop info (version ≥ 4)
        buf.writeByte(0);   // loop on/off
        buf.writeByte(0);   // max loop count
        buf.writeShort(0);  // loop start tick

        // ── 3. Note blocks (delta-encoded) ─────────────────────────────

        // NBS convention: prevTick starts at -1, so first tick-jump = tick - (-1) = tick + 1.
        // For a note at recording tick 0 → jumpa = 1 (NBS tick 1).
        // For a note at recording tick 5 → jumpa = 5 - 0 = 5 (NBS tick 6).
        int prevTick = -1;
        int noteCountWritten = 0;

        for (Map.Entry<Integer, Map<Integer, ParsedNote>> entry : byTick.entrySet()) {
            int tick = entry.getKey();
            Map<Integer, ParsedNote> tickNotes = entry.getValue();

            // Sort notes at this tick by layer index (ascending).
            // Already stored in a LinkedHashMap keyed by layer, but re-sort for safety.
            List<Map.Entry<Integer, ParsedNote>> sorted = new ArrayList<>(tickNotes.entrySet());
            sorted.sort(Map.Entry.comparingByKey());

            // Tick-jump = how many ticks to advance from previous note-tick
            int jumpa = tick - prevTick;
            if (jumpa <= 0) {
                warn("  INTERNAL: tick-jump must be positive, got " + jumpa
                    + " (tick=" + tick + ", prevTick=" + prevTick + ") — skipping tick group");
                continue;
            }
            buf.writeShort(jumpa);

            // Layer-jumps within this tick group.
            //
            // The NBS reader resets currb = -1 per tick group (open_song_nbs line 93).
            // A jumpb of 0 signals end-of-group (open_song_nbs line 96), so every
            // real layer-jump must be >= 1.  This is guaranteed because:
            //   (1) layers are sorted ascending,
            //   (2) duplicates were eliminated above.
            int prevLayer = -1;
            boolean tickGroupOk = true;

            for (Map.Entry<Integer, ParsedNote> ne : sorted) {
                int layer = ne.getKey();
                ParsedNote n = ne.getValue();
                int jumpb = layer - prevLayer;
                if (jumpb <= 0) {
                    warn("  INTERNAL: layer-jump must be positive, got " + jumpb
                        + " (layer=" + layer + ", prevLayer=" + prevLayer
                        + ") — skipping this tick group (data corruption would follow)");
                    tickGroupOk = false;
                    break;
                }
                buf.writeShort(jumpb);

                buf.writeByte(n.nbsInstrument);    // instrument (0–15, < song_first_custom_index=16)
                buf.writeByte(n.nbsKey);           // key (33–57)
                buf.writeByte(100);                // velocity (max)
                buf.writeByte(100);                // panning (center, range 0–200, 100=center)
                buf.writeShort(0);                 // pitch (signed short, 0 = no detune)

                prevLayer = layer;
                noteCountWritten++;
            }

            // Layer-jump = 0 signals "no more layers at this tick"
            // (skip if we broke early due to a safety check above)
            if (tickGroupOk) {
                buf.writeShort(0);
            }

            prevTick = tick;
        }

        warn("  Binary note section: " + noteCountWritten
            + " notes across " + byTick.size() + " tick(s)");

        // Tick-jump = 0 signals end of all notes
        buf.writeShort(0);

        // ── 4. Layer info ──────────────────────────────────────────────

        // For each NBS layer, write: name, lock, volume, stereo
        // We name layers after the instrument when the layer maps 1:1 to an instrument.
        // When there's a gap (some instruments unused), leave a default name.

        // Build reverse mapping: layer → instrument name
        String[] layerNames = new String[layerCount];
        Arrays.fill(layerNames, "Layer");
        for (Map.Entry<Integer, Integer> e : instrumentToLayer.entrySet()) {
            int inst = e.getKey();
            int layer = e.getValue();
            layerNames[layer] = NBS_INSTRUMENT_NAMES[inst];
        }

        for (int i = 0; i < layerCount; i++) {
            buf.writeString(layerNames[i]);  // layer name
            buf.writeByte(0);                // layer lock (unlocked)
            buf.writeByte(100);              // layer volume (100%)
            buf.writeByte(100);              // layer stereo (center)
        }

        // ── 5. Custom instruments ──────────────────────────────────────

        // No custom instruments — just write 0
        buf.writeByte(0);

        return buf.toByteArray();
    }

    // ── I/O helpers ───────────────────────────────────────────────────────

    private static void writeBytes(String path, byte[] data) {
        try {
            Path outPath = Paths.get(path);
            // Ensure parent directory exists
            Path parent = outPath.getParent();
            if (parent != null && !Files.isDirectory(parent)) {
                Files.createDirectories(parent);
            }
            Files.write(outPath, data,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);

            // Verify file was written correctly
            long writtenSize = Files.size(outPath);
            if (writtenSize != data.length) {
                throw new IOException("File size mismatch: wrote " + data.length +
                    " bytes but file is " + writtenSize + " bytes");
            }
            warn("  Wrote " + writtenSize + " bytes to " + outPath.getFileName());
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write: " + path, e);
        }
    }

    // ── Little-endian byte buffer ─────────────────────────────────────────

    /**
     * Simple growing byte buffer that writes NBS-style little-endian values.
     */
    private static class ByteArrayBuilder {
        private static final int DEFAULT_CAPACITY = 8192;

        private byte[] buf;
        private int pos;

        ByteArrayBuilder() {
            this.buf = new byte[DEFAULT_CAPACITY];
        }

        void writeByte(int value) {
            ensureCapacity(1);
            buf[pos++] = (byte) value;
        }

        void writeShort(int value) {
            ensureCapacity(2);
            buf[pos++] = (byte) (value & 0xFF);
            buf[pos++] = (byte) ((value >>> 8) & 0xFF);
        }

        void writeInt(int value) {
            ensureCapacity(4);
            buf[pos++] = (byte) (value & 0xFF);
            buf[pos++] = (byte) ((value >>> 8) & 0xFF);
            buf[pos++] = (byte) ((value >>> 16) & 0xFF);
            buf[pos++] = (byte) ((value >>> 24) & 0xFF);
        }

        void writeString(String str) {
            byte[] bytes = str.getBytes(StandardCharsets.UTF_8);
            writeInt(bytes.length);
            ensureCapacity(bytes.length);
            System.arraycopy(bytes, 0, buf, pos, bytes.length);
            pos += bytes.length;
        }

        byte[] toByteArray() {
            return Arrays.copyOf(buf, pos);
        }

        private void ensureCapacity(int additional) {
            if (pos + additional > buf.length) {
                int newCap = buf.length * 2;
                while (newCap < pos + additional) newCap *= 2;
                buf = Arrays.copyOf(buf, newCap);
            }
        }
    }
}
