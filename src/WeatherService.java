import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class WeatherService {

    public record Location(String name, double lat, double lon) {}

    // Everything is stored in °F / mph. We convert to °C only when displaying.
    public record Forecast(double highF, double lowF, int rainChance,
                           double windMph, double uvIndex, int weatherCode) {}

    // Same strings as the city menu in Bot.java. Swap for Open-Meteo geocoding later.
    private static final Map<String, Location> CITIES = Map.of(
            "Sacramento, CA", new Location("Sacramento, CA", 38.5816, -121.4944),
            "San Francisco, CA", new Location("San Francisco, CA", 37.7749, -122.4194),
            "Los Angeles, CA", new Location("Los Angeles, CA", 34.0522, -118.2437)
    );

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public static Location lookup(String city) {
        return CITIES.get(city);
    }

    public Forecast getForecast(Location loc) throws IOException, InterruptedException {
        String url = "https://api.open-meteo.com/v1/forecast"
                + "?latitude=" + loc.lat()
                + "&longitude=" + loc.lon()
                + "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max,"
                + "wind_speed_10m_max,uv_index_max,weather_code"
                + "&temperature_unit=fahrenheit&wind_speed_unit=mph"
                + "&timezone=auto&forecast_days=1";

        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) {
            throw new IOException("Open-Meteo returned HTTP " + res.statusCode());
        }
        return parse(res.body());
    }

    // Split out so it can be tested without hitting the network.
    static Forecast parse(String json) {
        JsonObject daily = JsonParser.parseString(json).getAsJsonObject().getAsJsonObject("daily");
        return new Forecast(
                first(daily, "temperature_2m_max").getAsDouble(),
                first(daily, "temperature_2m_min").getAsDouble(),
                first(daily, "precipitation_probability_max").isJsonNull() ? 0
                        : first(daily, "precipitation_probability_max").getAsInt(),
                first(daily, "wind_speed_10m_max").getAsDouble(),
                first(daily, "uv_index_max").getAsDouble(),
                first(daily, "weather_code").getAsInt()
        );
    }

    private static com.google.gson.JsonElement first(JsonObject daily, String key) {
        JsonArray arr = daily.getAsJsonArray(key);
        return arr.get(0);
    }

    // ---------- Output ----------

    public static String format(Forecast f, String units, String city) {
        boolean c = units.contains("C");
        return "**Weather for " + city + " today**\n"
                + describe(f.weatherCode()) + "\n"
                + "High: **" + temp(f.highF(), c) + "**  |  Low: **" + temp(f.lowF(), c) + "**\n"
                + "Chance of rain: **" + f.rainChance() + "%**\n\n"
                + "**What to wear:**\n" + recommend(f);
    }

    private static String temp(double f, boolean celsius) {
        return celsius ? Math.round((f - 32) * 5 / 9) + "°C" : Math.round(f) + "°F";
    }

    public static String recommend(Forecast f) {
        List<String> tips = new ArrayList<>();

        // Base outfit, mostly off the high
        double high = f.highF();
        if (high >= 90) tips.add("It's gonna be hot. Shorts, a light breathable shirt, and bring water.");
        else if (high >= 80) tips.add("Warm day. T-shirt and shorts will be fine.");
        else if (high >= 70) tips.add("Nice out. T-shirt with jeans or shorts.");
        else if (high >= 60) tips.add("Kinda mild. Long sleeve or a light jacket.");
        else if (high >= 50) tips.add("Chilly. Wear a jacket and pants.");
        else if (high >= 40) tips.add("Cold. Warm coat, pants, and maybe a beanie.");
        else tips.add("Freezing. Heavy coat, gloves, and a beanie.");

        // Big swing between morning and afternoon
        if (f.highF() - f.lowF() >= 25) {
            tips.add("Big temperature swing today, so dress in layers you can take off.");
        } else if (f.lowF() < 45 && f.highF() >= 60) {
            tips.add("Mornings will be cold, so grab a jacket for the start of the day.");
        }

        // Rain / snow
        int code = f.weatherCode();
        boolean snow = (code >= 71 && code <= 77) || code == 85 || code == 86;
        if (snow) {
            tips.add("Snow is possible, so wear waterproof boots and warm layers.");
        } else if (f.rainChance() >= 70) {
            tips.add("Rain is very likely. Bring a rain jacket and an umbrella.");
        } else if (f.rainChance() >= 40) {
            tips.add("Decent chance of rain. Toss an umbrella in your bag.");
        }

        // Wind and sun
        if (f.windMph() >= 20) tips.add("It's windy, so a windbreaker helps and hold onto your hat.");
        if (f.uvIndex() >= 6 && f.rainChance() < 70) tips.add("UV is high. Sunglasses and sunscreen.");

        StringBuilder sb = new StringBuilder();
        for (String t : tips) sb.append("• ").append(t).append("\n");
        return sb.toString().trim();
    }

    // Open-Meteo WMO weather codes, grouped
    private static String describe(int code) {
        if (code == 0) return "Clear skies";
        if (code <= 3) return "Partly cloudy";
        if (code == 45 || code == 48) return "Foggy";
        if (code >= 51 && code <= 57) return "Drizzle";
        if (code >= 61 && code <= 67) return "Rain";
        if (code >= 71 && code <= 77) return "Snow";
        if (code >= 80 && code <= 82) return "Rain showers";
        if (code == 85 || code == 86) return "Snow showers";
        if (code >= 95) return "Thunderstorms";
        return "Mixed conditions";
    }
}
