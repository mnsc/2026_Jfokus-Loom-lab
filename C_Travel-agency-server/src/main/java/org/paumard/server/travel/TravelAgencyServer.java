package org.paumard.server.travel;

import io.helidon.common.uri.UriInfo;
import io.helidon.config.Config;
import io.helidon.http.Status;
import io.helidon.http.media.MediaContext;
import io.helidon.http.media.jsonb.JsonbSupport;
import io.helidon.http.media.jsonp.JsonpSupport;
import io.helidon.webclient.api.ClientUri;
import io.helidon.webclient.api.WebClient;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.http.ServerRequest;
import io.helidon.webserver.staticcontent.StaticContentFeature;
import org.paumard.server.travel.model.city.Cities;
import org.paumard.server.travel.model.city.City;
import org.paumard.server.travel.model.company.Companies;
import org.paumard.server.travel.model.company.Company;
import org.paumard.server.travel.model.flight.Flight;
import org.paumard.server.travel.model.response.*;
import org.paumard.server.travel.model.weather.Weather;
import org.paumard.server.travel.model.weather.WeatherAgencies;
import org.paumard.server.travel.model.weather.WeatherAgency;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.StructuredTaskScope;
import java.util.function.Predicate;
import java.util.stream.Collectors;

public class TravelAgencyServer {

    public static ScopedValue<String> WEATHER_AGENCY_LICENCE_KEY =
            ScopedValue.newInstance();

    public record TravelRequest(String from, String to) {
    }

    public record QueryFlight(City from, City to) {
    }

    static QueryFlight queriedFlightFrom(ServerRequest request) {
        var travelRequest = request.content().as(TravelRequest.class);
        var cityFrom = Cities.byName(travelRequest.from());
        var destinationCity = Cities.byName(travelRequest.to());
        return new QueryFlight(cityFrom, destinationCity);
    }

    void main() throws UnknownHostException {

        Cities.readCitiesFrom("us-cities.txt");
        Companies.readCompaniesFrom("companies.txt");
        WeatherAgencies.readWeatherAgenciesFrom("weather-agencies.txt");

        var properties = readPropertiesFrom("server.properties");
        var WEATHER_SERVER_URI = createWeatherServerURI(properties);
        var COMPANY_SERVER_URI = createCompanyServerURI(properties);

        var TRAVEL_AGENCY_HOST = properties.getProperty("travel-agency.host");
        var TRAVEL_AGENCY_PORT = Integer.parseInt(properties.getProperty("travel-agency.port"));

        var routingBuilder = HttpRouting.builder();

        routingBuilder.get("/whoami", (req, res) -> {
            res.send("Current thread: " + Thread.currentThread());
        });

        Cities.registerCities(routingBuilder);

        routingBuilder.post("/travel", (req, res) -> {

            var queryFlight = queriedFlightFrom(req);
            var destinationCity = queryFlight.to();

            var travelResponse = ScopedValue
                    .where(WEATHER_AGENCY_LICENCE_KEY, "Universal Weather Servers Licence")
                    .call(
                            () -> queryFlightAndWeatherServer(COMPANY_SERVER_URI, WEATHER_SERVER_URI, queryFlight, destinationCity)
                    );
            res.status(Status.OK_200).send(travelResponse);
        });

        WebServer webServer = WebServer.builder().address(InetAddress.getLocalHost()).host(TRAVEL_AGENCY_HOST).port(TRAVEL_AGENCY_PORT).addFeature(StaticContentFeature.builder().addClasspath(b -> b.location("/static-content").welcome("index.html").context("/")).build()).routing(routingBuilder).mediaContext(MediaContext.builder().mediaSupportsDiscoverServices(false).addMediaSupport(JsonpSupport.create()).addMediaSupport(JsonbSupport.create(Config.empty())).build()).build();
        webServer.start();
    }

    static TravelResponse queryFlightAndWeatherServer(ClientUri COMPANY_SERVER_URI, ClientUri WEATHER_SERVER_URI, TravelAgencyServer.QueryFlight queryFlight, City destinationCity) throws InterruptedException {
        Predicate<StructuredTaskScope.Subtask<CompanyWeatherResponse>> subtaskPredicate =
                subtask -> switch (subtask.state()) {
                    case SUCCESS -> switch (subtask.get()) {
                        case CompanyResponse _ -> true; // cancels the scope
                        case WeatherResponse _ -> false;
                    };
                    case FAILED -> throw new IllegalStateException("Got a subtask in FAILED state");
                    case UNAVAILABLE -> throw new IllegalStateException("Got a subtask in UNAVAILABLE state");
                };

        try (var travelScope = StructuredTaskScope.open(StructuredTaskScope.Joiner.allUntil(subtaskPredicate))) {

            var companyResponseSubTask = travelScope.fork(() -> queryCompanyServer(COMPANY_SERVER_URI, queryFlight));
            StructuredTaskScope.Subtask<WeatherResponse> weatherResponseSubTask = travelScope.fork(() -> queryWeatherServer(WEATHER_SERVER_URI, destinationCity));

            travelScope.join();

            var companyResponse = companyResponseSubTask.get();
            var weatherResponse = switch (weatherResponseSubTask.state()) {
                case SUCCESS -> weatherResponseSubTask.get();
                case UNAVAILABLE -> new WeatherResponse.WeatherTimeout("Weather forecast took too long");
                case FAILED -> throw new IllegalStateException("Got a weather subtask in FAILED state");
            };

            return buildResponse(companyResponse, weatherResponse);
        }
    }

    static CompanyResponse queryCompanyServer(ClientUri COMPANY_SERVER_URI, QueryFlight queryFlight) {
        StructuredTaskScope.Joiner<CompanyResponse, Void> joiner = new StructuredTaskScope.Joiner<CompanyResponse, Void>() {
            public void onTimeout() {
            }

            public Void result() {
                return null;
            }
        };
        try (var companyScope = StructuredTaskScope.<CompanyResponse, Void>open(
                joiner,
                configuration -> configuration.withTimeout(Duration.ofMillis(350))
        )) {
            record CompanyTask(Company company, StructuredTaskScope.Subtask<CompanyResponse> task) {
            }

            var companySubtasks = Companies.companies().stream().map(company -> new CompanyTask(company, companyScope.fork(companyQuery(COMPANY_SERVER_URI, company, queryFlight)))).toList();

            companyScope.join();


            var map = companySubtasks.stream().collect(Collectors.partitioningBy(e -> e.task().state() == StructuredTaskScope.Subtask.State.SUCCESS && e.task().get() instanceof CompanyResponse.Priced));
            var companyPricedTravels = map.get(true).stream().map(CompanyTask::task).map(StructuredTaskScope.Subtask::get).map(CompanyResponse.Priced.class::cast).toList();

            var bestFlightOpt = companyPricedTravels.stream().min(Comparator.comparingInt(pt -> switch (pt) {
                case CompanyResponse.PricedSimpleFlight(_, _, int price) -> price;
                case CompanyResponse.PricedMultilegFlight(_, _, int price) -> price;
            }));
            if (bestFlightOpt.isPresent()) {
                return bestFlightOpt.orElseThrow();
            } else {
                return new CompanyResponse.NoFlightFromAnyCompany("No Flight found");
            }
        } catch (InterruptedException e) {
            return new CompanyResponse.NoFlightFromAnyCompany("Process interrupted: " + e.getMessage());
        }
    }

    static TravelResponse buildResponse(CompanyResponse companyResponse, WeatherResponse weatherResponse) {
        return switch (companyResponse) {
            case CompanyResponse.PricedSimpleFlight(
                    Company company, Flight.SimpleFlight simpleFlight, int price
            ) -> switch (weatherResponse) {
                case WeatherResponse.Weather(
                        WeatherAgency agency, String weather
                ) ->
                        new TravelResponse.SimpleFlightWeather(company, simpleFlight, price, new Weather(agency.name(), weather));
                case WeatherResponse.NoWeather _,
                     WeatherResponse.WeatherTimeout _,
                     WeatherResponse.BadLicence _->
                        new TravelResponse.SimpleFlightNoWeather(company, simpleFlight, price);
            };
            case CompanyResponse.PricedMultilegFlight(
                    Company company, Flight.MultilegFlight multilegFlight, int price
            ) -> switch (weatherResponse) {
                case WeatherResponse.Weather(WeatherAgency agency, String weather) ->
                        new TravelResponse.MultilegFlightWeather(company, multilegFlight, price, new Weather(agency.name(), weather));
                case WeatherResponse.NoWeather _,
                     WeatherResponse.WeatherTimeout _,
                     WeatherResponse.BadLicence _->
                        new TravelResponse.MultilegFlightNoWeather(company, multilegFlight, price);
            };
            case CompanyResponse.Failed error -> new TravelResponse.NoFlight(error.message());
        };
    }

    static WeatherResponse queryWeatherServer(ClientUri WEATHER_SERVER_URI, City destinationCity) throws InterruptedException {
        try (var weatherScope = StructuredTaskScope.<WeatherResponse, WeatherResponse>open(StructuredTaskScope.Joiner.anySuccessfulOrThrow())) {

            WeatherAgencies.weatherAgencies()
                    .forEach(
                            weatherAgency -> weatherScope.fork(
                                    weatherQuery(WEATHER_SERVER_URI, weatherAgency, destinationCity)
                            ));
            return weatherScope.join();
        }
    }

    static Callable<WeatherResponse> weatherQuery(ClientUri clientURI, WeatherAgency agency, City city) {
        var licenceKey = WEATHER_AGENCY_LICENCE_KEY.isBound() ?
                WEATHER_AGENCY_LICENCE_KEY.get() : "Unbound";
        return () -> {
            try (var response = WebClient.builder()
                    .addHeader("WEATHER_AGENCY_LICENCE_KEY", licenceKey)
                    .baseUri(clientURI).build()
                    .post("/weather/" + agency.tag())
                    .submit(city)) {
                if (response.status() == Status.OK_200) {
                    var weather = response.as(Weather.class);
                    return new WeatherResponse.Weather(agency, weather.weather());
                } else if (response.status() == Status.UNAUTHORIZED_401) {
                    var message = response.as(String.class);
                    return new WeatherResponse.BadLicence(message);
                } else {
                    return new WeatherResponse.NoWeather(agency);
                }
            }
        };
    }

    static Callable<CompanyResponse> companyQuery(ClientUri clientURI, Company company, QueryFlight flight) {
        return () -> {
            try (var response = WebClient.builder().baseUri(clientURI).build().post("/company/" + company.tag()).submit(flight)) {

                var companyServerResponse = CompanyServerResponse.of(response);
                return switch (companyServerResponse) {
                    case CompanyServerResponse.SimpleFlight(
                            Flight.SimpleFlight simpleFlight, int price
                    ) -> new CompanyResponse.PricedSimpleFlight(company, simpleFlight, price);
                    case CompanyServerResponse.MultilegFlight(
                            Flight.MultilegFlight multilegFlight, int price
                    ) -> new CompanyResponse.PricedMultilegFlight(company, multilegFlight, price);
                    case CompanyServerResponse.NoFlight(String message) ->
                            new CompanyResponse.NoFlight(company, message);
                    case CompanyServerResponse.Error(String message) -> new CompanyResponse.Error(company, message);
                };
            }
        };
    }


    private static ClientUri createCompanyServerURI(Properties properties) {
        var COMPANY_SERVER_HOST = properties.getProperty("companies.host");
        var COMPANY_SERVER_PORT = Integer.parseInt(properties.getProperty("companies.port"));
        var companyServerUriInfo = UriInfo.builder().host(COMPANY_SERVER_HOST).port(COMPANY_SERVER_PORT).build();
        var COMPANY_SERVER_URI = ClientUri.create(companyServerUriInfo);
        return COMPANY_SERVER_URI;
    }

    private static ClientUri createWeatherServerURI(Properties properties) {
        var WEATHER_SERVER_HOST = properties.getProperty("weather-agencies.host");
        var WEATHER_SERVER_PORT = Integer.parseInt(properties.getProperty("weather-agencies.port"));
        var weatherServerUriInfo = UriInfo.builder().host(WEATHER_SERVER_HOST).port(WEATHER_SERVER_PORT).build();
        var WEATHER_SERVER_URI = ClientUri.create(weatherServerUriInfo);
        return WEATHER_SERVER_URI;
    }

    private static Properties readPropertiesFrom(String fileName) {
        var properties = new Properties();
        try (var reader = Files.newBufferedReader(Path.of(fileName))) {
            properties.load(reader);
            return properties;
        } catch (IOException e) {
            IO.println("Error reading properties file " + e.getMessage());
            throw new RuntimeException(e);
        }
    }
}
