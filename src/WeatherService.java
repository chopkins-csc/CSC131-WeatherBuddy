import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

public class WeatherService {

    // ---------- Location ----------

    public record Location(
            String name,
            double lat,
            double lon,
            String zipCode,
            String timezone,
            String county
    ) {}

    // ---------- Forecast ----------

    // Everything is stored in Fahrenheit and mph.
    // Celsius conversion happens when displaying the forecast.
    public record Forecast(
            double highF,
            double lowF,
            int rainChance,
            double windMph,
            double uvIndex,
            int weatherCode
    ) {}

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    // ---------- Location Search ----------

    // Supports both US city names and ZIP codes.
    public List<Location> searchLocations(String query)
            throws IOException, InterruptedException {

        query = query.trim();

        if (query.length() < 2) {
            throw new IllegalArgumentException(
                    "Enter a city name or ZIP code."
            );
        }

        String encodedQuery = URLEncoder.encode(
                query,
                StandardCharsets.UTF_8
        );

        String url = "https://geocoding-api.open-meteo.com/v1/search"
                + "?name=" + encodedQuery
                + "&count=10"
                + "&language=en"
                + "&format=json"
                + "&countryCode=US";

        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(url)
                )
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();

        HttpResponse<String> response = http.send(
                request,
                HttpResponse.BodyHandlers.ofString()
        );

        if (response.statusCode() != 200) {
            throw new IOException(
                    "Open-Meteo Geocoding returned HTTP "
                            + response.statusCode()
            );
        }

        return parseLocations(response.body(), query);
    }

    // ---------- Parse Location Results ----------

    static List<Location> parseLocations(
            String json,
            String query
    ) {

        List<Location> locations = new ArrayList<>();

        JsonObject root = JsonParser.parseString(json)
                .getAsJsonObject();

        JsonArray results = root.getAsJsonArray("results");

        if (results == null || results.size() == 0) {
            return locations;
        }

        // Determine whether the user entered a ZIP code.
        boolean zipSearch = query.matches("[0-9]{5}");

        for (JsonElement element : results) {

            JsonObject result = element.getAsJsonObject();

            // Only accept US locations.
            String countryCode = getString(
                    result,
                    "country_code",
                    ""
            );

            if (!countryCode.equals("US")) {
                continue;
            }

            // ZIP searches must match the requested ZIP code.
            if (zipSearch && !matchesZipCode(result, query)) {
                continue;
            }

            String city = getString(
                    result,
                    "name",
                    "Unknown city"
            );

            String state = getString(
                    result,
                    "admin1",
                    ""
            );

            String county = getString(
                    result,
                    "admin2",
                    ""
            );

            String timezone = getString(
                    result,
                    "timezone",
                    "Unknown"
            );

            double lat = result.get("latitude").getAsDouble();
            double lon = result.get("longitude").getAsDouble();

            String locationName = state.isBlank()
                    ? city
                    : city + ", " + state;

            // Only store a ZIP code if the user searched by ZIP.
            String zipCode = zipSearch ? query : null;

            Location location = new Location(
                    locationName,
                    lat,
                    lon,
                    zipCode,
                    timezone,
                    county
            );

            // Avoid identical duplicate results.
            if (!locations.contains(location)) {
                locations.add(location);
            }
        }

        return locations;
    }

    // ---------- ZIP Code Matching ----------

    private static boolean matchesZipCode(
            JsonObject result,
            String requestedZip
    ) {

        JsonArray postcodes =
                result.getAsJsonArray("postcodes");

        if (postcodes == null) {
            return false;
        }

        for (JsonElement postcode : postcodes) {

            if (postcode.getAsString().equals(requestedZip)) {
                return true;
            }
        }

        return false;
    }

    // ---------- JSON Helpers ----------

    private static String getString(
            JsonObject object,
            String key,
            String defaultValue
    ) {

        JsonElement value = object.get(key);

        if (value == null || value.isJsonNull()) {
            return defaultValue;
        }

        return value.getAsString();
    }

    private static JsonElement first(
            JsonObject daily,
            String key
    ) {

        JsonArray arr = daily.getAsJsonArray(key);

        return arr.get(0);
    }

    // ---------- Weather API ----------

    public Forecast getForecast(Location loc)
            throws IOException, InterruptedException {

        if (loc == null) {
            throw new IllegalArgumentException(
                    "A valid location is required."
            );
        }

        String url = "https://api.open-meteo.com/v1/forecast"
                + "?latitude=" + loc.lat()
                + "&longitude=" + loc.lon()
                + "&daily=temperature_2m_max,"
                + "temperature_2m_min,"
                + "precipitation_probability_max,"
                + "wind_speed_10m_max,"
                + "uv_index_max,"
                + "weather_code"
                + "&temperature_unit=fahrenheit"
                + "&wind_speed_unit=mph"
                + "&timezone=auto"
                + "&forecast_days=1";

        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(url)
                )
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();

        HttpResponse<String> response = http.send(
                request,
                HttpResponse.BodyHandlers.ofString()
        );

        if (response.statusCode() != 200) {
            throw new IOException(
                    "Open-Meteo Forecast returned HTTP "
                            + response.statusCode()
            );
        }

        return parse(response.body());
    }

    // ---------- Parse Forecast Response ----------

    // Split out so it can be tested without hitting the network.
    static Forecast parse(String json) {

        JsonObject daily = JsonParser.parseString(json)
                .getAsJsonObject()
                .getAsJsonObject("daily");

        return new Forecast(
                first(
                        daily,
                        "temperature_2m_max"
                ).getAsDouble(),

                first(
                        daily,
                        "temperature_2m_min"
                ).getAsDouble(),

                first(
                        daily,
                        "precipitation_probability_max"
                ).isJsonNull()
                        ? 0
                        : first(
                        daily,
                        "precipitation_probability_max"
                ).getAsInt(),

                first(
                        daily,
                        "wind_speed_10m_max"
                ).getAsDouble(),

                first(
                        daily,
                        "uv_index_max"
                ).getAsDouble(),

                first(
                        daily,
                        "weather_code"
                ).getAsInt()
        );
    }

    // ---------- Weather Output ----------

    public static String format(
            Forecast f,
            String units,
            String city
    ) {

        boolean celsius = units.contains("C");

        return "**Weather for " + city + " today**\n"
                + describe(f.weatherCode()) + "\n"
                + "High: **" + temp(f.highF(), celsius) + "**"
                + "  |  "
                + "Low: **" + temp(f.lowF(), celsius) + "**\n"
                + "Chance of rain: **" + f.rainChance() + "%**\n\n"
                + "**What to wear:**\n"
                + recommend(f);
    }

    // ---------- Temperature Conversion ----------

    private static String temp(
            double fahrenheit,
            boolean celsius
    ) {

        if (celsius) {

            return Math.round(
                    (fahrenheit - 32) * 5 / 9
            ) + "°C";
        }

        return Math.round(fahrenheit) + "°F";
    }

    // ---------- Clothing Recommendations ----------

    public static String recommend(Forecast f) {

        List<String> tips = new ArrayList<>();

        // Base outfit, mostly based on the high temperature.
        double high = f.highF();

        if (high >= 90) {

            tips.add(
                    "It's gonna be hot. Shorts, a light breathable "
                            + "shirt, and bring water."
            );

        } else if (high >= 80) {

            tips.add(
                    "Warm day. T-shirt and shorts will be fine."
            );

        } else if (high >= 70) {

            tips.add(
                    "Nice out. T-shirt with jeans or shorts."
            );

        } else if (high >= 60) {

            tips.add(
                    "Kinda mild. Long sleeve or a light jacket."
            );

        } else if (high >= 50) {

            tips.add(
                    "Chilly. Wear a jacket and pants."
            );

        } else if (high >= 40) {

            tips.add(
                    "Cold. Warm coat, pants, and maybe a beanie."
            );

        } else {

            tips.add(
                    "Freezing. Heavy coat, gloves, and a beanie."
            );
        }

        // Big temperature swing between morning and afternoon.
        if (f.highF() - f.lowF() >= 25) {

            tips.add(
                    "Big temperature swing today, so dress in "
                            + "layers you can take off."
            );

        } else if (f.lowF() < 45 && f.highF() >= 60) {

            tips.add(
                    "Mornings will be cold, so grab a jacket "
                            + "for the start of the day."
            );
        }

        // Rain and snow.
        int code = f.weatherCode();

        boolean snow = (code >= 71 && code <= 77)
                || code == 85
                || code == 86;

        if (snow) {

            tips.add(
                    "Snow is possible, so wear waterproof boots "
                            + "and warm layers."
            );

        } else if (f.rainChance() >= 70) {

            tips.add(
                    "Rain is very likely. Bring a rain jacket "
                            + "and an umbrella."
            );

        } else if (f.rainChance() >= 40) {

            tips.add(
                    "Decent chance of rain. Toss an umbrella "
                            + "in your bag."
            );
        }

        // Wind.
        if (f.windMph() >= 20) {

            tips.add(
                    "It's windy, so a windbreaker helps "
                            + "and hold onto your hat."
            );
        }

        // Sun and UV index.
        if (f.uvIndex() >= 6 && f.rainChance() < 70) {

            tips.add(
                    "UV is high. Sunglasses and sunscreen."
            );
        }

        StringBuilder sb = new StringBuilder();

        for (String tip : tips) {

            sb.append("• ")
                    .append(tip)
                    .append("\n");
        }

        return sb.toString().trim();
    }

    // ---------- Weather Code Descriptions ----------

    // Open-Meteo WMO weather codes, grouped.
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