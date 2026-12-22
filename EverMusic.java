package musik;

import com.google.gson.*;
import de.maxhenkel.voicechat.api.*;
import de.maxhenkel.voicechat.api.audiochannel.AudioPlayer;
import de.maxhenkel.voicechat.api.audiochannel.StaticAudioChannel;
import de.maxhenkel.voicechat.api.events.*;
import de.maxhenkel.voicechat.api.opus.OpusEncoder;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Display;
import org.bukkit.entity.TextDisplay;
import org.bukkit.util.Vector;
import java.io.File;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bukkit.Material;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class EverMusic extends JavaPlugin implements Listener, VoicechatPlugin {
    private static final String API = "https://api.audius.co/v1/tracks/";
    private final HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(10)).build();
    private final Map<UUID, Song> playing = new ConcurrentHashMap<>();
    private final Set<UUID> searching = ConcurrentHashMap.newKeySet();
    private volatile VoicechatServerApi voice;
    private final Map<UUID, List<Track>> queues = new HashMap<>();
    private final Map<UUID, Track> current = new HashMap<>();
    private final Map<UUID, Integer> loop = new HashMap<>(); // 1 = lagu, 2 = semua
    private static final String[] LOOP = {"§cMati", "§aLagu ini", "§aSemua antrean"};

    private final Map<UUID, Lyric> lyrics = new HashMap<>();
    private final Set<UUID> importing = new HashSet<>();

    static class Lyric {
        Song song;
        TreeMap<Double, String> lines;
        TextDisplay display;
    }

    record Track(String id, String title, String artist, int duration) {}

    static class Menu implements InventoryHolder {
        final List<Track> tracks;
        final int page;
        final int mode; // 0 = lagu, 1 = antrean, 2 = playlist
        Inventory inv;
        Menu(List<Track> t, int page, int mode) { tracks = t; this.page = page; this.mode = mode; }
        public Inventory getInventory() { return inv; }
    }

    @Override public void onEnable() {
        BukkitVoicechatService service = getServer().getServicesManager().load(BukkitVoicechatService.class);
        if (service != null) service.registerPlugin(this);
        getServer().getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskTimer(this, this::actionBar, 20L, 20L);
        Bukkit.getScheduler().runTaskTimer(this, this::showLyrics, 4L, 4L);
        new File(getDataFolder(), "import").mkdirs();
    }

    @Override public void onDisable() { playing.values().forEach(Song::stop);
        lyrics.values().forEach(l -> { if (l.display != null) l.display.remove(); }); }

    @Override public String getPluginId() { return "evermusic"; }

    @Override public void registerEvents(EventRegistration reg) {
        reg.registerEvent(VoicechatServerStartedEvent.class, e -> {
            voice = e.getVoicechat();
            voice.registerVolumeCategory(voice.volumeCategoryBuilder().setId("musik").setName("Musik").build());
        });
    }

    @Override public boolean onCommand(CommandSender sender, Command c, String label, String[] args) {
        if (!(sender instanceof Player p)) return true;
        String q = String.join(" ", args);
        if (args.length > 0 && args[0].equalsIgnoreCase("import")) { importList(p, q.substring(6).trim()); return true; }
        if (q.equalsIgnoreCase("stop")) { stop(p.getUniqueId()); current.remove(p.getUniqueId()); }
        else openMenu(p, q);
        return true;
    }

    private void openMenu(Player p, String query) {
        p.sendMessage("§7Mencari lagu...");
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                String url = query.isEmpty() ? API + "trending?app_name=EverMusic"
                        : API + "search?app_name=EverMusic&query=" + URLEncoder.encode(query, StandardCharsets.UTF_8);
                HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(15)).build(), HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() != 200) throw new IllegalStateException("HTTP " + res.statusCode());
                List<Track> tracks = new ArrayList<>();
                for (JsonElement el : JsonParser.parseString(res.body()).getAsJsonObject().getAsJsonArray("data")) {
                    tracks.add(parse(el.getAsJsonObject()));
                    if (tracks.size() == 45) break;
                }
                Bukkit.getScheduler().runTask(this, () -> show(p, tracks, 0, 0));
            } catch (Exception ex) {
                p.sendMessage("§cGagal mengambil lagu: " + ex.getMessage());
            }
        });
    }

    private static Track parse(JsonObject o) {
        return new Track(o.get("id").getAsString(), o.get("title").getAsString(),
                o.getAsJsonObject("user").get("name").getAsString(),
                o.has("duration") && !o.get("duration").isJsonNull() ? o.get("duration").getAsInt() : 0);
    }

    private void show(Player p, List<Track> tracks, int wanted, int mode) {
        UUID id = p.getUniqueId();
        int pages = Math.max(1, (tracks.size() + 26) / 27);
        int page = Math.max(0, Math.min(wanted, pages - 1));
        Menu menu = new Menu(tracks, page, mode);
        menu.inv = Bukkit.createInventory(menu, 54, Component.text(
                "§d♪ EverMusic §7(Hal. " + (page + 1) + "/" + pages + ")"));
        Track now = current.get(id);
        menu.inv.setItem(4, item(Material.NOTE_BLOCK, "§dSedang diputar",
                now == null ? "Tidak ada" : now.title() + " - " + now.artist()));
        Material[] discs = {Material.MUSIC_DISC_CAT, Material.MUSIC_DISC_BLOCKS, Material.MUSIC_DISC_CHIRP,
                Material.MUSIC_DISC_FAR, Material.MUSIC_DISC_MALL, Material.MUSIC_DISC_STRAD};
        for (int i = page * 27, slot = 9; i < tracks.size() && slot < 36; i++, slot++)
            menu.inv.setItem(slot, item(discs[i % discs.length], "§b" + tracks.get(i).title(), tracks.get(i).artist(),
                    mode == 0 ? "Klik kiri: putar" : mode == 1 ? "Klik: hapus dari antrean" : "Klik kiri: putar",
                    mode == 0 ? "Klik kanan: simpan ke playlist" : mode == 2 ? "Klik kanan: hapus" : ""));
        menu.inv.setItem(40, item(Material.BOOK,
                "§bAntrean Lagu (" + queues.getOrDefault(id, List.of()).size() + ")",
                "Klik kiri untuk lihat antrean", "Klik kanan untuk kosongkan antrean"));
        menu.inv.setItem(41, item(Material.CHEST, "§dPlaylist Saya (" + playlist(id).size() + ")", "Klik untuk membuka"));
        if (mode == 2) menu.inv.setItem(39, item(Material.LIME_DYE, "§aPutar semua"));
        if (page > 0) menu.inv.setItem(45, item(Material.ARROW, "Halaman sebelumnya"));
        menu.inv.setItem(46, item(Material.FEATHER, "Cari lagu", "Ketik judul di chat"));
        menu.inv.setItem(47, item(Material.BARRIER, "§cStop"));
        menu.inv.setItem(48, item(Material.REPEATER, "Loop: " + LOOP[loop.getOrDefault(id, 0)], "Klik untuk ganti mode"));
        menu.inv.setItem(49, item(Material.BLAZE_ROD, "Lewati lagu"));
        if (page < pages - 1) menu.inv.setItem(53, item(Material.ARROW, "Halaman berikutnya"));
        p.openInventory(menu.inv);
    }

    private ItemStack item(Material m, String name, String... lore) {
        ItemStack it = new ItemStack(m);
        ItemMeta meta = it.getItemMeta();
        meta.displayName(Component.text(name));
        meta.lore(Arrays.stream(lore).<Component>map(Component::text).toList());
        meta.addItemFlags(ItemFlag.values());
        it.setItemMeta(meta);
        return it;
    }

    @EventHandler public void onClick(InventoryClickEvent e) {
        if (!(e.getInventory().getHolder() instanceof Menu menu)) return;
        e.setCancelled(true);
        Player p = (Player) e.getWhoClicked();
        int slot = e.getRawSlot();
        UUID id = p.getUniqueId();
        List<Track> queue = queues.computeIfAbsent(id, k -> new ArrayList<>());
        if (slot >= 9 && slot < 36) {
            int i = menu.page * 27 + slot - 9;
            if (i >= menu.tracks.size()) return;
            Track t = menu.tracks.get(i);
            List<Track> saved = playlist(id);
            if (menu.mode == 1) {
                queue.remove(t);
            } else if (e.isRightClick()) {
                if (menu.mode == 2) saved.remove(t);
                else if (!saved.contains(t)) { saved.add(t); p.sendMessage("§a♥ Disimpan: " + t.title()); }
                save(id, saved);
            } else if (playing.containsKey(id)) {
                queue.add(t);
                p.sendMessage("§a+ Antrean: " + t.title());
            } else play(p, t);
        } else if (slot == 40) {
            if (e.isRightClick()) queue.clear();
            else { show(p, new ArrayList<>(queue), 0, 1); return; }
        } else if (slot == 41) { show(p, playlist(id), 0, 2); return; }
        else if (slot == 39 && menu.mode == 2) {
            List<Track> all = playlist(id);
            if (all.isEmpty()) return;
            stop(id);
            queue.clear();
            queue.addAll(all);
            next(p);
        } else if (slot == 45) { show(p, menu.tracks, menu.page - 1, menu.mode); return; }
        else if (slot == 53) { show(p, menu.tracks, menu.page + 1, menu.mode); return; }
        else if (slot == 46) {
            searching.add(id);
            p.closeInventory();
            p.sendMessage("§aKetik judul lagu di chat.");
            return;
        } else if (slot == 47) { stop(id); current.remove(id); }
        else if (slot == 48) { loop.put(id, (loop.getOrDefault(id, 0) + 1) % 3); }
        else if (slot == 49) { stop(id); next(p); }
        else return;
        show(p, menu.mode == 1 ? new ArrayList<>(queue) : menu.mode == 2 ? playlist(id) : menu.tracks, menu.page, menu.mode);
    }

    private List<Track> playlist(UUID id) {
        List<Track> list = new ArrayList<>();
        for (String line : getConfig().getStringList("playlists." + id)) {
            String[] x = line.split("\t", 4);
            if (x.length == 4) list.add(new Track(x[0], x[1], x[2], Integer.parseInt(x[3])));
        }
        return list;
    }

    private void save(UUID id, List<Track> list) {
        getConfig().set("playlists." + id, list.stream()
                .map(t -> t.id() + "\t" + t.title().replace('\t', ' ') + "\t" + t.artist().replace('\t', ' ') + "\t" + t.duration()).toList());
        saveConfig();
    }

    private static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }

    private String get(String url) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url))
                .header("User-Agent", "EverMusic/1.0").timeout(Duration.ofSeconds(15)).build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IllegalStateException("HTTP " + r.statusCode());
        return r.body();
    }

    private void loadLyrics(UUID id, Track t, Song song) {
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                String body = get("https://lrclib.net/api/search?track_name=" + enc(t.title())
                        + "&artist_name=" + enc(t.artist()));
                for (JsonElement el : JsonParser.parseString(body).getAsJsonArray()) {
                    JsonObject o = el.getAsJsonObject();
                    if (!o.has("syncedLyrics") || o.get("syncedLyrics").isJsonNull()) continue;
                    if (Math.abs(o.get("duration").getAsDouble() - t.duration()) > 5) continue; // versi lain
                    TreeMap<Double, String> lines = new TreeMap<>();
                    Pattern pat = Pattern.compile("\\[(\\d+):(\\d+(?:\\.\\d+)?)\\](.*)");
                    for (String line : o.get("syncedLyrics").getAsString().split("\n")) {
                        Matcher m = pat.matcher(line.trim());
                        if (m.matches()) lines.put(Integer.parseInt(m.group(1)) * 60
                                + Double.parseDouble(m.group(2)), m.group(3).trim());
                    }
                    Bukkit.getScheduler().runTask(this, () -> {
                        if (playing.get(id) != song) return;
                        Lyric l = new Lyric();
                        l.song = song;
                        l.lines = lines;
                        Lyric old = lyrics.put(id, l);
                        if (old != null && old.display != null) old.display.remove();
                    });
                    return;
                }
            } catch (Exception ex) {
                getLogger().warning("Lirik gagal diambil: " + ex.getMessage());
            }
        });
    }

    /** Teks melayang di depan pemain, hanya terlihat oleh dia. */
    private void showLyrics() {
        lyrics.entrySet().removeIf(en -> {
            Lyric l = en.getValue();
            Player p = Bukkit.getPlayer(en.getKey());
            if (p == null || playing.get(en.getKey()) != l.song) {
                if (l.display != null) l.display.remove();
                return true;
            }
            Location loc = p.getEyeLocation();
            Vector dir = loc.getDirection().setY(0);
            if (dir.lengthSquared() < 0.01) return false; // sedang lihat lurus atas/bawah
            loc.add(dir.normalize().multiply(3)).add(0, 0.8, 0);
            loc.setYaw(0);
            loc.setPitch(0);
            if (l.display == null || !l.display.isValid() || !l.display.getWorld().equals(loc.getWorld())) {
                if (l.display != null) l.display.remove();
                l.display = loc.getWorld().spawn(loc, TextDisplay.class, d -> {
                    d.setVisibleByDefault(false);
                    d.setPersistent(false);
                    d.setBillboard(Display.Billboard.CENTER);
                    d.setTeleportDuration(4);
                });
                p.showEntity(this, l.display);
            } else l.display.teleport(loc);
            var line = l.lines.floorEntry(l.song.time());
            l.display.text(Component.text(line == null ? "♪" : line.getValue()));
            return false;
        });
    }

    private static String clean(String s) { return s.toLowerCase().replaceAll("\\(.*?\\)|[^\\p{L}\\p{N}]", ""); }

    private static List<String> csv(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder b = new StringBuilder();
        boolean quoted = false;
        for (char c : line.toCharArray()) {
            if (c == '"') quoted = !quoted;
            else if (c == ',' && !quoted) { out.add(b.toString().trim()); b.setLength(0); }
            else b.append(c);
        }
        out.add(b.toString().trim());
        return out;
    }

    /** Baca plugins/EverMusic/import/NamaPemain.csv atau .txt, cocokkan ke Audius. */
    private void importList(Player p, String wanted) {
        UUID id = p.getUniqueId();
        File dir = new File(getDataFolder(), "import");
        File csvFile = new File(dir, p.getName() + ".csv");
        File file = csvFile.exists() ? csvFile : new File(dir, p.getName() + ".txt");
        if (!file.exists()) {
            p.sendMessage("§cTaruh file di plugins/EverMusic/import/" + p.getName() + ".csv atau .txt");
            return;
        }
        if (!importing.add(id)) return;
        p.sendMessage("§7Mengimpor playlist, tunggu sebentar...");
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            List<Track> found = new ArrayList<>();
            List<String> missing = new ArrayList<>();
            try {
                List<String> rows = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
                int title = 0, artist = 1, list = -1, start = 0;
                boolean isCsv = file.equals(csvFile);
                if (isCsv && !rows.isEmpty()) {
                    List<String> head = csv(rows.get(0).replace("\uFEFF", "").toLowerCase());
                    if (head.contains("track name")) {
                        title = head.indexOf("track name");
                        artist = head.indexOf("artist name");
                        list = head.indexOf("playlist name");
                        start = 1;
                    }
                }
                if (list >= 0 && wanted.isEmpty()) {
                    Set<String> names = new LinkedHashSet<>();
                    for (String row : rows.subList(start, rows.size())) {
                        List<String> c = csv(row);
                        if (c.size() > list && !c.get(list).startsWith("Favorite A")) names.add(c.get(list));
                    }
                    p.sendMessage("§eKetik /musik import <nama>. Pilihan: " + String.join(", ", names));
                    Bukkit.getScheduler().runTask(this, () -> importing.remove(id));
                    return;
                }
                int tried = 0;
                for (int i = start; i < rows.size() && tried < 400; i++) {
                    String name, by = "";
                    if (isCsv) {
                        List<String> c = csv(rows.get(i));
                        if (c.size() <= title) continue;
                        if (list >= 0 && (c.size() <= list || !c.get(list).equalsIgnoreCase(wanted))) continue;
                        name = c.get(title);
                        if (artist >= 0 && artist < c.size()) by = c.get(artist);
                    } else {
                        String[] x = rows.get(i).split(" - ", 2); // Artis - Judul
                        name = x[x.length - 1].trim();
                        if (x.length == 2) by = x[0].trim();
                    }
                    if (name.isEmpty()) continue;
                    if (++tried % 50 == 0) p.sendMessage("§7Sudah dicek " + tried + " lagu...");
                    try {
                        String body = get(API + "search?app_name=EverMusic&query=" + enc(name + " " + by));
                        Track hit = null;
                        for (JsonElement el : JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("data")) {
                            Track t = parse(el.getAsJsonObject());
                            if (!clean(name).isEmpty() && clean(t.title()).contains(clean(name))) { hit = t; break; }
                        }
                        if (hit == null) missing.add(name); else found.add(hit);
                    } catch (Exception ex) {
                        missing.add(name);
                    }
                    Thread.sleep(300);
                }
            } catch (Exception ex) {
                p.sendMessage("§cGagal membaca file: " + ex.getMessage());
            }
            Bukkit.getScheduler().runTask(this, () -> {
                importing.remove(id);
                List<Track> saved = playlist(id);
                for (Track t : found) if (!saved.contains(t)) saved.add(t);
                save(id, saved);
                p.sendMessage("§aKetemu " + found.size() + " lagu, tidak ketemu " + missing.size() + ".");
                if (!missing.isEmpty()) p.sendMessage("§7Tidak ketemu: " + String.join(", ", missing.subList(0, Math.min(20, missing.size()))));
            });
        });
    }

    private void actionBar() {
        playing.forEach((id, song) -> {
            Player p = Bukkit.getPlayer(id);
            Track t = current.get(id);
            if (p == null || t == null) return;
            p.sendActionBar(Component.text("§d♪ §f" + t.title() + " §7- " + t.artist()
                    + " §b[" + time(song.seconds()) + " / " + time(t.duration()) + "]"));
        });
    }

    private static String time(int s) { return "%d:%02d".formatted(s / 60, s % 60); }

    private void next(Player p) {
        List<Track> queue = queues.get(p.getUniqueId());
        current.remove(p.getUniqueId());
        if (queue != null && !queue.isEmpty()) play(p, queue.remove(0));
    }

    @EventHandler public void onDrag(InventoryDragEvent e) {
        if (e.getInventory().getHolder() instanceof Menu) e.setCancelled(true);
    }

    @EventHandler public void onChat(AsyncChatEvent e) {
        Player p = e.getPlayer();
        if (!searching.remove(p.getUniqueId())) return;
        e.setCancelled(true);
        String q = PlainTextComponentSerializer.plainText().serialize(e.message());
        Bukkit.getScheduler().runTask(this, () -> openMenu(p, q));
    }

    @EventHandler public void onQuit(PlayerQuitEvent e) {
        searching.remove(e.getPlayer().getUniqueId());
        UUID id = e.getPlayer().getUniqueId();
        stop(id);
        queues.remove(id);
        current.remove(id);
        loop.remove(id);
    }

    private void stop(UUID id) {
        Song old = playing.remove(id);
        if (old != null) old.stop();
    }

    private void play(Player p, Track t) {
        VoicechatServerApi api = voice;
        VoicechatConnection con = api == null ? null : api.getConnectionOf(p.getUniqueId());
        if (con == null || !con.isConnected()) {
            p.sendMessage("§cSimple Voice Chat kamu belum tersambung.");
            return;
        }
        stop(p.getUniqueId());
        StaticAudioChannel channel = api.createStaticAudioChannel(UUID.randomUUID(),
                api.fromServerLevel(p.getWorld()), con);
        if (channel == null) return;
        channel.setCategory("musik");
        Song song = new Song();
        OpusEncoder encoder = api.createEncoder();
        playing.put(p.getUniqueId(), song);
        current.put(p.getUniqueId(), t);
        AudioPlayer audio = api.createAudioPlayer(channel, encoder, song::next);
        audio.setOnStopped(() -> {
            if (!isEnabled()) return;
            Bukkit.getScheduler().runTask(this, () -> {
                UUID id = p.getUniqueId();
                if (!playing.remove(id, song)) return; // dihentikan manual
                song.stop();
                int mode = loop.getOrDefault(id, 0);
                if (mode == 1) { play(p, t); return; }
                if (mode == 2) queues.computeIfAbsent(id, k -> new ArrayList<>()).add(t);
                next(p);
            });
        });
        song.start(audio, encoder);
        loadLyrics(p.getUniqueId(), t, song);
        p.sendMessage("§a♪ " + t.title() + " - " + t.artist());
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                HttpResponse<InputStream> res = http.send(HttpRequest.newBuilder(
                        URI.create(API + t.id() + "/stream?app_name=EverMusic")).build(),
                        HttpResponse.BodyHandlers.ofInputStream());
                if (res.statusCode() != 200) {
                    res.body().close();
                    throw new IllegalStateException("HTTP " + res.statusCode());
                }
                song.decode(res.body());
            } catch (Exception ex) {
                p.sendMessage("§cLagu tidak bisa diputar.");
                Bukkit.getScheduler().runTask(this, () -> loop.remove(p.getUniqueId()));
                song.stop();
            }
        });
    }
}
musik;

import com.google.gson.*;
import de.maxhenkel.voicechat.api.*;
import de.maxhenkel.voicechat.api.audiochannel.AudioPlayer;
import de.maxhenkel.voicechat.api.audiochannel.StaticAudioChannel;
import de.maxhenkel.voicechat.api.events.*;
import de.maxhenkel.voicechat.api.opus.OpusEncoder;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class EverMusic extends JavaPlugin implements Listener, VoicechatPlugin {
    private static final String API = "https://api.audius.co/v1/tracks/";
    private final HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(10)).build();
    private final Map<UUID, Song> playing = new ConcurrentHashMap<>();
    private final Set<UUID> searching = ConcurrentHashMap.newKeySet();
    private volatile VoicechatServerApi voice;
    private final Map<UUID, List<Track>> queues = new HashMap<>();
    private final Map<UUID, Track> current = new HashMap<>();
    private final Map<UUID, Integer> loop = new HashMap<>(); // 1 = lagu, 2 = semua
    private static final String[] LOOP = {"§cMati", "§aLagu ini", "§aSemua antrean"};

    record Track(String id, String title, String artist, int duration) {}

    static class Menu implements InventoryHolder {
        final List<Track> tracks;
        final int page;
        final int mode; // 0 = lagu, 1 = antrean, 2 = playlist
        Inventory inv;
        Menu(List<Track> t, int page, int mode) { tracks = t; this.page = page; this.mode = mode; }
        public Inventory getInventory() { return inv; }
    }

    @Override public void onEnable() {
        BukkitVoicechatService service = getServer().getServicesManager().load(BukkitVoicechatService.class);
        if (service != null) service.registerPlugin(this);
        getServer().getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskTimer(this, this::actionBar, 20L, 20L);
    }

    @Override public void onDisable() { playing.values().forEach(Song::stop); }

    @Override public String getPluginId() { return "evermusic"; }

    @Override public void registerEvents(EventRegistration reg) {
        reg.registerEvent(VoicechatServerStartedEvent.class, e -> {
            voice = e.getVoicechat();
            voice.registerVolumeCategory(voice.volumeCategoryBuilder().setId("musik").setName("Musik").build());
        });
    }

    @Override public boolean onCommand(CommandSender sender, Command c, String label, String[] args) {
        if (!(sender instanceof Player p)) return true;
        String q = String.join(" ", args);
        if (q.equalsIgnoreCase("stop")) { stop(p.getUniqueId()); current.remove(p.getUniqueId()); }
        else openMenu(p, q);
        return true;
    }

    private void openMenu(Player p, String query) {
        p.sendMessage("§7Mencari lagu...");
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                String url = query.isEmpty() ? API + "trending?app_name=EverMusic"
                        : API + "search?app_name=EverMusic&query=" + URLEncoder.encode(query, StandardCharsets.UTF_8);
                HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(15)).build(), HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() != 200) throw new IllegalStateException("HTTP " + res.statusCode());
                List<Track> tracks = new ArrayList<>();
                for (JsonElement el : JsonParser.parseString(res.body()).getAsJsonObject().getAsJsonArray("data")) {
                    JsonObject o = el.getAsJsonObject();
                    tracks.add(new Track(o.get("id").getAsString(), o.get("title").getAsString(),
                            o.getAsJsonObject("user").get("name").getAsString(),
                            o.has("duration") && !o.get("duration").isJsonNull() ? o.get("duration").getAsInt() : 0));
                    if (tracks.size() == 45) break;
                }
                Bukkit.getScheduler().runTask(this, () -> show(p, tracks, 0, 0));
            } catch (Exception ex) {
                p.sendMessage("§cGagal mengambil lagu: " + ex.getMessage());
            }
        });
    }

    private void show(Player p, List<Track> tracks, int wanted, int mode) {
        UUID id = p.getUniqueId();
        int pages = Math.max(1, (tracks.size() + 26) / 27);
        int page = Math.max(0, Math.min(wanted, pages - 1));
        Menu menu = new Menu(tracks, page, mode);
        menu.inv = Bukkit.createInventory(menu, 54, Component.text(
                "§d♪ EverMusic §7(Hal. " + (page + 1) + "/" + pages + ")"));
        Track now = current.get(id);
        menu.inv.setItem(4, item(Material.NOTE_BLOCK, "§dSedang diputar",
                now == null ? "Tidak ada" : now.title() + " - " + now.artist()));
        Material[] discs = {Material.MUSIC_DISC_CAT, Material.MUSIC_DISC_BLOCKS, Material.MUSIC_DISC_CHIRP,
                Material.MUSIC_DISC_FAR, Material.MUSIC_DISC_MALL, Material.MUSIC_DISC_STRAD};
        for (int i = page * 27, slot = 9; i < tracks.size() && slot < 36; i++, slot++)
            menu.inv.setItem(slot, item(discs[i % discs.length], "§b" + tracks.get(i).title(), tracks.get(i).artist(),
                    mode == 0 ? "Klik kiri: putar" : mode == 1 ? "Klik: hapus dari antrean" : "Klik kiri: putar",
                    mode == 0 ? "Klik kanan: simpan ke playlist" : mode == 2 ? "Klik kanan: hapus" : ""));
        menu.inv.setItem(40, item(Material.BOOK,
                "§bAntrean Lagu (" + queues.getOrDefault(id, List.of()).size() + ")",
                "Klik kiri untuk lihat antrean", "Klik kanan untuk kosongkan antrean"));
        menu.inv.setItem(41, item(Material.CHEST, "§dPlaylist Saya (" + playlist(id).size() + ")", "Klik untuk membuka"));
        if (mode == 2) menu.inv.setItem(39, item(Material.LIME_DYE, "§aPutar semua"));
        if (page > 0) menu.inv.setItem(45, item(Material.ARROW, "Halaman sebelumnya"));
        menu.inv.setItem(46, item(Material.FEATHER, "Cari lagu", "Ketik judul di chat"));
        menu.inv.setItem(47, item(Material.BARRIER, "§cStop"));
        menu.inv.setItem(48, item(Material.REPEATER, "Loop: " + LOOP[loop.getOrDefault(id, 0)], "Klik untuk ganti mode"));
        menu.inv.setItem(49, item(Material.BLAZE_ROD, "Lewati lagu"));
        if (page < pages - 1) menu.inv.setItem(53, item(Material.ARROW, "Halaman berikutnya"));
        p.openInventory(menu.inv);
    }

    private ItemStack item(Material m, String name, String... lore) {
        ItemStack it = new ItemStack(m);
        ItemMeta meta = it.getItemMeta();
        meta.displayName(Component.text(name));
        meta.lore(Arrays.stream(lore).<Component>map(Component::text).toList());
        meta.addItemFlags(ItemFlag.values());
        it.setItemMeta(meta);
        return it;
    }

    @EventHandler public void onClick(InventoryClickEvent e) {
        if (!(e.getInventory().getHolder() instanceof Menu menu)) return;
        e.setCancelled(true);
        Player p = (Player) e.getWhoClicked();
        int slot = e.getRawSlot();
        UUID id = p.getUniqueId();
        List<Track> queue = queues.computeIfAbsent(id, k -> new ArrayList<>());
        if (slot >= 9 && slot < 36) {
            int i = menu.page * 27 + slot - 9;
            if (i >= menu.tracks.size()) return;
            Track t = menu.tracks.get(i);
            List<Track> saved = playlist(id);
            if (menu.mode == 1) {
                queue.remove(t);
            } else if (e.isRightClick()) {
                if (menu.mode == 2) saved.remove(t);
                else if (!saved.contains(t)) { saved.add(t); p.sendMessage("§a♥ Disimpan: " + t.title()); }
                save(id, saved);
            } else if (playing.containsKey(id)) {
                queue.add(t);
                p.sendMessage("§a+ Antrean: " + t.title());
            } else play(p, t);
        } else if (slot == 40) {
            if (e.isRightClick()) queue.clear();
            else { show(p, new ArrayList<>(queue), 0, 1); return; }
        } else if (slot == 41) { show(p, playlist(id), 0, 2); return; }
        else if (slot == 39 && menu.mode == 2) {
            List<Track> all = playlist(id);
            if (all.isEmpty()) return;
            stop(id);
            queue.clear();
            queue.addAll(all);
            next(p);
        } else if (slot == 45) { show(p, menu.tracks, menu.page - 1, menu.mode); return; }
        else if (slot == 53) { show(p, menu.tracks, menu.page + 1, menu.mode); return; }
        else if (slot == 46) {
            searching.add(id);
            p.closeInventory();
            p.sendMessage("§aKetik judul lagu di chat.");
            return;
        } else if (slot == 47) { stop(id); current.remove(id); }
        else if (slot == 48) { loop.put(id, (loop.getOrDefault(id, 0) + 1) % 3); }
        else if (slot == 49) { stop(id); next(p); }
        else return;
        show(p, menu.mode == 1 ? new ArrayList<>(queue) : menu.mode == 2 ? playlist(id) : menu.tracks, menu.page, menu.mode);
    }

    private List<Track> playlist(UUID id) {
        List<Track> list = new ArrayList<>();
        for (String line : getConfig().getStringList("playlists." + id)) {
            String[] x = line.split("\t", 4);
            if (x.length == 4) list.add(new Track(x[0], x[1], x[2], Integer.parseInt(x[3])));
        }
        return list;
    }

    private void save(UUID id, List<Track> list) {
        getConfig().set("playlists." + id, list.stream()
                .map(t -> t.id() + "\t" + t.title().replace('\t', ' ') + "\t" + t.artist().replace('\t', ' ') + "\t" + t.duration()).toList());
        saveConfig();
    }

    private void actionBar() {
        playing.forEach((id, song) -> {
            Player p = Bukkit.getPlayer(id);
            Track t = current.get(id);
            if (p == null || t == null) return;
            p.sendActionBar(Component.text("§d♪ §f" + t.title() + " §7- " + t.artist()
                    + " §b[" + time(song.seconds()) + " / " + time(t.duration()) + "]"));
        });
    }

    private static String time(int s) { return "%d:%02d".formatted(s / 60, s % 60); }

    private void next(Player p) {
        List<Track> queue = queues.get(p.getUniqueId());
        current.remove(p.getUniqueId());
        if (queue != null && !queue.isEmpty()) play(p, queue.remove(0));
    }

    @EventHandler public void onDrag(InventoryDragEvent e) {
        if (e.getInventory().getHolder() instanceof Menu) e.setCancelled(true);
    }

    @EventHandler public void onChat(AsyncChatEvent e) {
        Player p = e.getPlayer();
        if (!searching.remove(p.getUniqueId())) return;
        e.setCancelled(true);
        String q = PlainTextComponentSerializer.plainText().serialize(e.message());
        Bukkit.getScheduler().runTask(this, () -> openMenu(p, q));
    }

    @EventHandler public void onQuit(PlayerQuitEvent e) {
        searching.remove(e.getPlayer().getUniqueId());
        UUID id = e.getPlayer().getUniqueId();
        stop(id);
        queues.remove(id);
        current.remove(id);
        loop.remove(id);
    }

    private void stop(UUID id) {
        Song old = playing.remove(id);
        if (old != null) old.stop();
    }

    private void play(Player p, Track t) {
        VoicechatServerApi api = voice;
        VoicechatConnection con = api == null ? null : api.getConnectionOf(p.getUniqueId());
        if (con == null || !con.isConnected()) {
            p.sendMessage("§cSimple Voice Chat kamu belum tersambung.");
            return;
        }
        stop(p.getUniqueId());
        StaticAudioChannel channel = api.createStaticAudioChannel(UUID.randomUUID(),
                api.fromServerLevel(p.getWorld()), con);
        if (channel == null) return;
        channel.setCategory("musik");
        Song song = new Song();
        OpusEncoder encoder = api.createEncoder();
        playing.put(p.getUniqueId(), song);
        current.put(p.getUniqueId(), t);
        AudioPlayer audio = api.createAudioPlayer(channel, encoder, song::next);
        audio.setOnStopped(() -> {
            if (!isEnabled()) return;
            Bukkit.getScheduler().runTask(this, () -> {
                UUID id = p.getUniqueId();
                if (!playing.remove(id, song)) return; // dihentikan manual
                song.stop();
                int mode = loop.getOrDefault(id, 0);
                if (mode == 1) { play(p, t); return; }
                if (mode == 2) queues.computeIfAbsent(id, k -> new ArrayList<>()).add(t);
                next(p);
            });
        });
        song.start(audio, encoder);
        p.sendMessage("§a♪ " + t.title() + " - " + t.artist());
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                HttpResponse<InputStream> res = http.send(HttpRequest.newBuilder(
                        URI.create(API + t.id() + "/stream?app_name=EverMusic")).build(),
                        HttpResponse.BodyHandlers.ofInputStream());
                if (res.statusCode() != 200) {
                    res.body().close();
                    throw new IllegalStateException("HTTP " + res.statusCode());
                }
                song.decode(res.body());
            } catch (Exception ex) {
                p.sendMessage("§cLagu tidak bisa diputar.");
                Bukkit.getScheduler().runTask(this, () -> loop.remove(p.getUniqueId()));
                song.stop();
            }
        });
    }
}
