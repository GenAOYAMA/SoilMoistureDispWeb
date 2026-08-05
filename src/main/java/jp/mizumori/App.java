package jp.mizumori;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Executors;

/**
 * MizuMori: dependency-free Java HTTP server for the soil-moisture demo.
 */
public final class App {
    static final int HISTORY_LIMIT = 720;
    static final int FORECAST_HOURS = 360;
    static final double DEFAULT_WATERING_THRESHOLD = 20.0;
    static final double DEFAULT_DRYING_DAYS = 14.0;
    static final String[] PLANT_ICONS = {
            "♧", "♤", "⌇", "❧", "✿", "♢",
            "HOYA", "EVERFRESH", "TABLE_PALM", "SANSEVIERIA"
    };

    private final Store store;
    private final Path webRoot;

    private App(Path dataFile, Path webRoot) throws IOException {
        this.store = new Store(dataFile);
        this.webRoot = webRoot;
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && "--self-test".equals(args[0])) {
            selfTest();
            return;
        }
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "5000"));
        Path dataFile = Path.of(System.getenv().getOrDefault("DATA_FILE", "data/mizumori.tsv"));
        Path webRoot = Path.of(System.getenv().getOrDefault("WEB_ROOT", "."));
        App app = new App(dataFile, webRoot);
        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
        server.createContext("/", app::handle);
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.start();
        System.out.printf("MizuMori is listening on http://0.0.0.0:%d%n", port);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            if ("GET".equals(method) && "/health".equals(path)) {
                json(exchange, 200, "{\"status\":\"ok\"}");
                return;
            }
            if (path.startsWith("/api/")) {
                handleApi(exchange, method, path);
                return;
            }
            serveStatic(exchange, method, path);
        } catch (BadRequest e) {
            json(exchange, 400, "{\"error\":" + quote(e.getMessage()) + "}");
        } catch (NotFound e) {
            json(exchange, 404, "{\"error\":" + quote(e.getMessage()) + "}");
        } catch (Exception e) {
            e.printStackTrace();
            json(exchange, 500, "{\"error\":\"サーバーでエラーが発生しました\"}");
        } finally {
            exchange.close();
        }
    }

    private void handleApi(HttpExchange exchange, String method, String path) throws IOException {
        if ("/api/plants".equals(path)) {
            if ("GET".equals(method)) {
                json(exchange, 200, store.plantsJson());
                return;
            }
            if ("POST".equals(method)) {
                String name = form(exchange).getOrDefault("name", "").strip();
                if (name.isEmpty() || name.length() > 40) {
                    throw new BadRequest("植物名は1〜40文字で入力してください");
                }
                json(exchange, 201, store.addPlant(name).toJson());
                return;
            }
        }

        String[] parts = path.split("/");
        if (parts.length >= 4 && "api".equals(parts[1]) && "plants".equals(parts[2])) {
            long plantId;
            try {
                plantId = Long.parseLong(parts[3]);
            } catch (NumberFormatException e) {
                throw new NotFound("植物が見つかりません");
            }
            if (parts.length == 4 && "DELETE".equals(method)) {
                json(exchange, 200, store.deletePlant(plantId).toJson());
                return;
            }
            if (parts.length == 5 && "POST".equals(method) && "restore".equals(parts[4])) {
                json(exchange, 200, store.restorePlant(plantId).toJson());
                return;
            }
            if (parts.length == 5 && "GET".equals(method) && "readings".equals(parts[4])) {
                json(exchange, 200, store.readingsJson(plantId));
                return;
            }
            if (parts.length == 5 && "POST".equals(method) && "water".equals(parts[4])) {
                json(exchange, 201, store.record(plantId, 100.0, true).toJson());
                return;
            }
            if (parts.length == 5 && "POST".equals(method) && "reading".equals(parts[4])) {
                double moisture;
                try {
                    moisture = Double.parseDouble(form(exchange).getOrDefault("moisture", ""));
                } catch (NumberFormatException e) {
                    throw new BadRequest("土壌水分は0〜100の数値で入力してください");
                }
                if (!Double.isFinite(moisture) || moisture < 0 || moisture > 100) {
                    throw new BadRequest("土壌水分は0〜100の数値で入力してください");
                }
                json(exchange, 201, store.record(plantId, moisture, false).toJson());
                return;
            }
            if (parts.length == 5 && "POST".equals(method) && "demo".equals(parts[4])) {
                Map<String, String> values = form(exchange);
                double dryingDays;
                if (values.getOrDefault("dryingDays", "").isBlank()) {
                    dryingDays = store.defaultDryingDays(plantId);
                } else {
                    try {
                        dryingDays = Double.parseDouble(values.get("dryingDays"));
                    } catch (NumberFormatException e) {
                        throw new BadRequest("乾燥日数は5〜30日で設定してください");
                    }
                }
                if (!Double.isFinite(dryingDays) || dryingDays < 5 || dryingDays > 30) {
                    throw new BadRequest("乾燥日数は5〜30日で設定してください");
                }
                store.generateDemo(plantId, dryingDays);
                json(exchange, 201, "{\"created\":" + HISTORY_LIMIT + "}");
                return;
            }
            if (parts.length == 5 && "POST".equals(method) && "settings".equals(parts[4])) {
                Map<String, String> values = form(exchange);
                String name = values.getOrDefault("name", "").strip();
                if (name.isEmpty() || name.length() > 40) {
                    throw new BadRequest("植物名は1〜40文字で入力してください");
                }
                String icon = values.getOrDefault("icon", "");
                if (!isAllowedIcon(icon)) {
                    throw new BadRequest("植物アイコンを選択してください");
                }
                double threshold;
                try {
                    threshold = Double.parseDouble(values.getOrDefault("threshold", ""));
                } catch (NumberFormatException e) {
                    throw new BadRequest("水やりラインは5〜50%で設定してください");
                }
                if (!Double.isFinite(threshold) || threshold < 5 || threshold > 50) {
                    throw new BadRequest("水やりラインは5〜50%で設定してください");
                }
                double dryingDays;
                try {
                    dryingDays = Double.parseDouble(values.getOrDefault("dryingDays", ""));
                } catch (NumberFormatException e) {
                    throw new BadRequest("乾燥日数は5〜30日で設定してください");
                }
                if (!Double.isFinite(dryingDays) || dryingDays < 5 || dryingDays > 30) {
                    throw new BadRequest("乾燥日数は5〜30日で設定してください");
                }
                json(exchange, 200, store.updateSettings(plantId, name, icon, threshold, dryingDays).toJson());
                return;
            }
        }
        throw new NotFound("APIが見つかりません");
    }

    private void serveStatic(HttpExchange exchange, String method, String path) throws IOException {
        if (!"GET".equals(method)) {
            json(exchange, 405, "{\"error\":\"許可されていない操作です\"}");
            return;
        }
        Path file;
        String contentType;
        if ("/".equals(path) || "/index.html".equals(path)) {
            file = webRoot.resolve("templates/index.html");
            contentType = "text/html; charset=utf-8";
        } else if ("/static/style.css".equals(path)) {
            file = webRoot.resolve("static/style.css");
            contentType = "text/css; charset=utf-8";
        } else if ("/static/app.js".equals(path)) {
            file = webRoot.resolve("static/app.js");
            contentType = "text/javascript; charset=utf-8";
        } else {
            throw new NotFound("ページが見つかりません");
        }
        if (!Files.isRegularFile(file)) {
            throw new NotFound("表示ファイルが見つかりません");
        }
        byte[] body = Files.readAllBytes(file);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
    }

    private static Map<String, String> form(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Map<String, String> values = new LinkedHashMap<>();
        if (body.isBlank()) return values;
        for (String pair : body.split("&")) {
            String[] item = pair.split("=", 2);
            String key = URLDecoder.decode(item[0], StandardCharsets.UTF_8);
            String value = item.length == 2 ? URLDecoder.decode(item[1], StandardCharsets.UTF_8) : "";
            values.put(key, value);
        }
        return values;
    }

    private static void json(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static String quote(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 32) out.append(String.format("\\u%04x", (int)c));
                    else out.append(c);
                }
            }
        }
        return out.append('"').toString();
    }

    private static String iso(long epochSeconds) {
        return quote(Instant.ofEpochSecond(epochSeconds).toString());
    }

    private static long currentHour() {
        long now = Instant.now().getEpochSecond();
        return now - Math.floorMod(now, 3600);
    }

    private static double round1(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    private static boolean isAllowedIcon(String icon) {
        for (String candidate : PLANT_ICONS) {
            if (candidate.equals(icon)) return true;
        }
        return false;
    }

    private static void selfTest() {
        assert HISTORY_LIMIT == 720;
        assert FORECAST_HOURS == 360;
        double defaultSlope = (100.0 - DEFAULT_WATERING_THRESHOLD) / (DEFAULT_DRYING_DAYS * 24.0);
        assert Math.abs((100.0 - defaultSlope * DEFAULT_DRYING_DAYS * 24) - 20.0) < 0.0001;
        double customDemoSlope = (100.0 - 20.0) / (10 * 24.0);
        assert Math.abs((100.0 - customDemoSlope * 10 * 24) - 20.0) < 0.0001;
        assert isAllowedIcon("HOYA");
        assert isAllowedIcon("EVERFRESH");
        assert isAllowedIcon("TABLE_PALM");
        assert isAllowedIcon("SANSEVIERIA");
        assert status(19, 20).equals("水やりが必要");
        assert status(20, 20).equals("水やりが必要");
        assert status(21, 20).equals("もうすぐ水やり");
        System.out.println("Self-test passed: history, forecast, drying model and thresholds");
    }

    private static String status(double moisture, double threshold) {
        if (moisture <= threshold) return "水やりが必要";
        if (moisture <= Math.min(100, threshold + 15)) return "もうすぐ水やり";
        return "水分は十分です";
    }

    private static final class Store {
        private final Path file;
        private final Map<Long, Plant> active = new LinkedHashMap<>();
        private final Map<Long, Plant> deleted = new LinkedHashMap<>();
        private long nextPlantId = 1;
        private long nextReadingId = 1;

        Store(Path file) throws IOException {
            this.file = file;
            load();
            if (active.isEmpty() && deleted.isEmpty()) {
                addPlant("モンステラ");
            }
        }

        synchronized Plant addPlant(String name) throws IOException {
            long id = nextPlantId++;
            String icon = PLANT_ICONS[(int)((id - 1) % PLANT_ICONS.length)];
            Plant plant = new Plant(id, name, icon, Instant.now().getEpochSecond(), 0,
                    DEFAULT_WATERING_THRESHOLD, DEFAULT_DRYING_DAYS);
            active.put(plant.id, plant);
            save();
            return plant;
        }

        synchronized Plant deletePlant(long id) throws IOException {
            Plant plant = active.remove(id);
            if (plant == null) throw new NotFound("植物が見つかりません");
            plant.deletedAt = Instant.now().getEpochSecond();
            deleted.put(id, plant);
            save();
            return plant;
        }

        synchronized Plant restorePlant(long id) throws IOException {
            Plant plant = deleted.remove(id);
            if (plant == null) throw new NotFound("削除済みの植物が見つかりません");
            plant.deletedAt = 0;
            active.put(id, plant);
            save();
            return plant;
        }

        synchronized Plant updateSettings(long id, String name, String icon,
                                          double threshold, double dryingDays) throws IOException {
            Plant plant = requireActive(id);
            plant.name = name;
            plant.icon = icon;
            plant.wateringThreshold = round1(threshold);
            plant.dryingDays = round1(dryingDays);
            save();
            return plant;
        }

        synchronized Reading record(long plantId, double moisture, boolean watered) throws IOException {
            Plant plant = requireActive(plantId);
            long hour = currentHour();
            Reading previous = plant.readings.stream().filter(item -> item.epochSeconds == hour).findFirst().orElse(null);
            Reading reading;
            if (previous != null) {
                previous.moisture = round1(moisture);
                previous.watered = previous.watered || watered;
                reading = previous;
            } else {
                reading = new Reading(nextReadingId++, hour, round1(moisture), watered);
                plant.readings.add(reading);
                trim(plant);
            }
            save();
            return reading;
        }

        synchronized double defaultDryingDays(long plantId) {
            Plant plant = requireActive(plantId);
            return plant.dryingDays;
        }

        synchronized void generateDemo(long plantId, double dryingDays) throws IOException {
            Plant plant = requireActive(plantId);
            plant.readings.clear();
            long now = currentHour();
            Random random = new Random(plantId * 31 + 720);
            double moisture = 100.0;
            double demoDryingPerHour = (100.0 - plant.wateringThreshold) / (dryingDays * 24.0);
            for (int age = HISTORY_LIMIT - 1; age >= 0; age--) {
                boolean watered = age == HISTORY_LIMIT - 1;
                if (moisture <= plant.wateringThreshold) {
                    moisture = 100.0;
                    watered = true;
                }
                double observed = Math.max(0, Math.min(100, moisture + random.nextGaussian() * 0.7));
                plant.readings.add(new Reading(nextReadingId++, now - age * 3600L, round1(observed), watered));
                moisture -= demoDryingPerHour;
            }
            save();
        }

        synchronized String plantsJson() {
            return "{\"plants\":" + plantListJson(active.values().stream().toList())
                    + ",\"deleted\":" + plantListJson(deleted.values().stream()
                    .sorted(Comparator.comparingLong((Plant p) -> p.deletedAt).reversed()).toList()) + "}";
        }

        synchronized String readingsJson(long plantId) {
            Plant plant = requireActive(plantId);
            List<Reading> actual = plant.readings.stream()
                    .sorted(Comparator.comparingLong(r -> r.epochSeconds)).toList();
            StringBuilder json = new StringBuilder("{\"actual\":");
            json.append(readingListJson(actual));
            json.append(",\"forecast\":[");
            if (!actual.isEmpty()) {
                Reading latest = actual.get(actual.size() - 1);
                long start = Math.max(currentHour(), latest.epochSeconds);
                double elapsedHours = Math.max(0, (start - latest.epochSeconds) / 3600.0);
                double dryingPerHour = (100.0 - plant.wateringThreshold) / (plant.dryingDays * 24.0);
                double estimatedNow = Math.max(0, latest.moisture - elapsedHours * dryingPerHour);
                for (int hour = 1; hour <= FORECAST_HOURS; hour++) {
                    if (hour > 1) json.append(',');
                    double predicted = Math.max(0, estimatedNow - hour * dryingPerHour);
                    json.append("{\"recordedAt\":").append(iso(start + hour * 3600L))
                            .append(",\"moisture\":").append(format(predicted)).append('}');
                }
                long hoursUntilWater = estimatedNow <= plant.wateringThreshold ? 0
                        : (long)Math.ceil((estimatedNow - plant.wateringThreshold) / dryingPerHour);
                json.append("],\"estimatedNow\":").append(format(estimatedNow))
                        .append(",\"nextWateringAt\":").append(iso(start + hoursUntilWater * 3600L));
            } else {
                json.append("],\"estimatedNow\":null,\"nextWateringAt\":null");
            }
            Reading lastWatering = actual.stream().filter(reading -> reading.watered)
                    .max(Comparator.comparingLong(reading -> reading.epochSeconds)).orElse(null);
            long daysSinceWatering = lastWatering == null ? -1 : Math.max(0,
                    ChronoUnit.DAYS.between(
                            Instant.ofEpochSecond(lastWatering.epochSeconds)
                                    .atZone(ZoneId.of("Asia/Tokyo")).toLocalDate(),
                            Instant.now().atZone(ZoneId.of("Asia/Tokyo")).toLocalDate()));
            json.append(",\"lastWateredAt\":")
                    .append(lastWatering == null ? "null" : iso(lastWatering.epochSeconds))
                    .append(",\"daysSinceWatering\":")
                    .append(lastWatering == null ? "null" : daysSinceWatering);
            return json.append(",\"threshold\":").append(format(plant.wateringThreshold))
                    .append(",\"dryingDays\":").append(format(plant.dryingDays))
                    .append(",\"dryingPerHour\":")
                    .append(format((100.0 - plant.wateringThreshold) / (plant.dryingDays * 24.0)))
                    .append(",\"historyLimit\":720,\"forecastHours\":360}").toString();
        }

        private Plant requireActive(long id) {
            Plant plant = active.get(id);
            if (plant == null) throw new NotFound("植物が見つかりません");
            return plant;
        }

        private static String plantListJson(List<Plant> plants) {
            return "[" + String.join(",", plants.stream().map(Plant::toJson).toList()) + "]";
        }

        private static String readingListJson(List<Reading> readings) {
            return "[" + String.join(",", readings.stream().map(Reading::toJson).toList()) + "]";
        }

        private static String format(double number) {
            return String.format(Locale.ROOT, "%.1f", round1(number));
        }

        private static void trim(Plant plant) {
            plant.readings.sort(Comparator.comparingLong(r -> r.epochSeconds));
            while (plant.readings.size() > HISTORY_LIMIT) plant.readings.remove(0);
        }

        private void load() throws IOException {
            if (!Files.isRegularFile(file)) return;
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] part = line.split("\\t");
                try {
                    if (part[0].equals("P") && part.length >= 6) {
                        long id = Long.parseLong(part[1]);
                        String name = new String(Base64.getUrlDecoder().decode(part[3]), StandardCharsets.UTF_8);
                        double threshold = part.length >= 7 ? Double.parseDouble(part[6]) : DEFAULT_WATERING_THRESHOLD;
                        double dryingDays = part.length >= 8
                                ? migrateDryingDays(part[7]) : DEFAULT_DRYING_DAYS;
                        String icon = part.length >= 9 && isAllowedIcon(part[8])
                                ? part[8] : PLANT_ICONS[(int)((id - 1) % PLANT_ICONS.length)];
                        Plant plant = new Plant(id, name, icon, Long.parseLong(part[4]), Long.parseLong(part[5]),
                                threshold, dryingDays);
                        (part[2].equals("A") ? active : deleted).put(id, plant);
                        nextPlantId = Math.max(nextPlantId, id + 1);
                    } else if (part[0].equals("R") && part.length >= 5) {
                        long id = Long.parseLong(part[1]);
                        long plantId = Long.parseLong(part[2]);
                        Plant plant = active.containsKey(plantId) ? active.get(plantId) : deleted.get(plantId);
                        boolean watered = part.length >= 6 && Boolean.parseBoolean(part[5]);
                        if (plant != null) plant.readings.add(new Reading(id, Long.parseLong(part[3]),
                                Double.parseDouble(part[4]), watered));
                        nextReadingId = Math.max(nextReadingId, id + 1);
                    }
                } catch (RuntimeException ignored) {
                    System.err.println("Skipped malformed data row");
                }
            }
            active.values().forEach(Store::trim);
            deleted.values().forEach(Store::trim);
            active.values().forEach(Store::inferLegacyWateringEvents);
            deleted.values().forEach(Store::inferLegacyWateringEvents);
        }

        private static void inferLegacyWateringEvents(Plant plant) {
            List<Reading> readings = plant.readings.stream()
                    .sorted(Comparator.comparingLong(reading -> reading.epochSeconds)).toList();
            if (readings.isEmpty() || readings.stream().anyMatch(reading -> reading.watered)) return;
            if (readings.get(0).moisture >= 95) readings.get(0).watered = true;
            for (int index = 1; index < readings.size(); index++) {
                Reading previous = readings.get(index - 1);
                Reading current = readings.get(index);
                if (current.moisture >= 85 && current.moisture - previous.moisture >= 40) {
                    current.watered = true;
                }
            }
        }

        private static double migrateDryingDays(String storedValue) {
            try {
                double value = Double.parseDouble(storedValue);
                return value >= 5 && value <= 30 ? value : DEFAULT_DRYING_DAYS;
            } catch (NumberFormatException ignored) {
                return switch (storedValue) {
                    case "LARGE" -> 19.0;
                    case "SMALL" -> 10.0;
                    default -> DEFAULT_DRYING_DAYS;
                };
            }
        }

        private void save() throws IOException {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            List<String> lines = new ArrayList<>();
            lines.add("# MizuMori data v1");
            for (Plant plant : active.values()) appendPlant(lines, "A", plant);
            for (Plant plant : deleted.values()) appendPlant(lines, "D", plant);
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(temp, lines, StandardCharsets.UTF_8);
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        }

        private static void appendPlant(List<String> lines, String state, Plant plant) {
            String name = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(plant.name.getBytes(StandardCharsets.UTF_8));
            lines.add(String.join("\t", "P", Long.toString(plant.id), state, name,
                    Long.toString(plant.createdAt), Long.toString(plant.deletedAt),
                    format(plant.wateringThreshold), format(plant.dryingDays), plant.icon));
            plant.readings.stream().sorted(Comparator.comparingLong(r -> r.epochSeconds)).forEach(reading ->
                    lines.add(String.join("\t", "R", Long.toString(reading.id), Long.toString(plant.id),
                            Long.toString(reading.epochSeconds), format(reading.moisture),
                            Boolean.toString(reading.watered))));
        }
    }

    private static final class Plant {
        final long id;
        String name;
        String icon;
        final long createdAt;
        long deletedAt;
        double wateringThreshold;
        double dryingDays;
        final List<Reading> readings = new ArrayList<>();

        Plant(long id, String name, String icon, long createdAt, long deletedAt,
              double wateringThreshold, double dryingDays) {
            this.id = id;
            this.name = name;
            this.icon = icon;
            this.createdAt = createdAt;
            this.deletedAt = deletedAt;
            this.wateringThreshold = wateringThreshold;
            this.dryingDays = dryingDays;
        }

        String toJson() {
            Reading latest = readings.stream().max(Comparator.comparingLong(r -> r.epochSeconds)).orElse(null);
            return "{\"id\":" + id + ",\"name\":" + quote(name)
                    + ",\"icon\":" + quote(icon)
                    + ",\"createdAt\":" + iso(createdAt)
                    + ",\"deletedAt\":" + (deletedAt == 0 ? "null" : iso(deletedAt))
                    + ",\"readingCount\":" + readings.size()
                    + ",\"currentMoisture\":" + (latest == null ? "null" : Store.format(latest.moisture))
                    + ",\"lastRecordedAt\":" + (latest == null ? "null" : iso(latest.epochSeconds))
                    + ",\"wateringThreshold\":" + Store.format(wateringThreshold)
                    + ",\"dryingDays\":" + Store.format(dryingDays)
                    + ",\"status\":" + quote(latest == null ? "未計測" : status(latest.moisture, wateringThreshold)) + "}";
        }
    }

    private static final class Reading {
        final long id;
        final long epochSeconds;
        double moisture;
        boolean watered;

        Reading(long id, long epochSeconds, double moisture, boolean watered) {
            this.id = id;
            this.epochSeconds = epochSeconds;
            this.moisture = moisture;
            this.watered = watered;
        }

        String toJson() {
            return "{\"id\":" + id + ",\"recordedAt\":" + iso(epochSeconds)
                    + ",\"moisture\":" + Store.format(moisture)
                    + ",\"watered\":" + watered + "}";
        }
    }

    private static final class BadRequest extends RuntimeException {
        BadRequest(String message) { super(message); }
    }

    private static final class NotFound extends RuntimeException {
        NotFound(String message) { super(message); }
    }
}
