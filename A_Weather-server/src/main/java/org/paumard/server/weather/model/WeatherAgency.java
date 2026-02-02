package org.paumard.server.weather.model;

import io.helidon.http.Status;
import io.helidon.webserver.http.Handler;
import org.paumard.server.weather.WeatherServer;

import java.io.UncheckedIOException;
import java.util.Objects;
import java.util.regex.Pattern;

public record WeatherAgency(String name, String tag, int average, int dispersion) {


    public record WeatherAgencyDTO(String name, String tag) {
        public WeatherAgencyDTO {
            Objects.requireNonNull(name);
            Objects.requireNonNull(tag);
        }

        public WeatherAgencyDTO(WeatherAgency weatherAgency) {
            this(weatherAgency.name(), weatherAgency.tag());
        }
    }

    public WeatherAgency {
        Objects.requireNonNull(name);
        Objects.requireNonNull(tag);
    }

    public Handler handler() {
        return (request, response) -> {
            WeatherServer.sleepFor(average, dispersion);

            var licenceKeyOptional = request.headers().stream().filter(header -> header.name().equalsIgnoreCase("WEATHER_AGENCY_LICENCE_KEY")).map(header -> header.allValues().getFirst()).findFirst();

            var payload = switch (licenceKeyOptional.orElse("No licence key found")) {
                case "Universal Weather Servers Licence" -> Weather.randomFor(name);
                case "No licence key found" -> "No licence key found";
                default -> "Incorrect licence key";
            };
            try {
                switch (payload) {
                    case String message -> response.
                            status(Status.UNAUTHORIZED_401).
                            send(message);
                    case Weather weather -> response.
                            status(Status.OK_200).
                            send(weather);

                    default -> response.
                            status(Status.NOT_FOUND_404).
                            send("You should not see this");
                }
            } catch (UncheckedIOException e) {
                IO.println("Sending the weather was interrupted for " + name);
            }
        };
    }

    public static WeatherAgency of(String line) {
        var elements = Pattern.compile(",").splitAsStream(line).toArray(String[]::new);
        var name = elements[0].trim();
        var tag = elements[1].trim();
        int average = Integer.parseInt(elements[2].trim());
        int dispersion = Integer.parseInt(elements[3].trim());
        return new WeatherAgency(name, tag, average, dispersion);
    }
}
