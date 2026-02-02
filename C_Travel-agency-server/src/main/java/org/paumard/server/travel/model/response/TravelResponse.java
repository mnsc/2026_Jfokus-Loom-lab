package org.paumard.server.travel.model.response;

import org.paumard.server.travel.model.company.Company;
import org.paumard.server.travel.model.flight.Flight;
import org.paumard.server.travel.model.weather.Weather;

public sealed interface TravelResponse {

    record SimpleFlightWeather(
            Company company,
            Flight.SimpleFlight simpleFlight,
            int price, Weather weather)
            implements TravelResponse {
    }

    record MultilegFlightWeather(
            Company company,
            Flight.MultilegFlight multilegFlight,
            int price, Weather weather)
            implements TravelResponse {
    }

    record SimpleFlightNoWeather(
            Company company,
            Flight.SimpleFlight simpleFlight,
            int price)
            implements TravelResponse {
    }

    record MultilegFlightNoWeather(
            Company company,
            Flight.MultilegFlight multilegFlight,
            int price)
            implements TravelResponse {
    }

    record NoFlight(String message)
            implements TravelResponse {
    }
}