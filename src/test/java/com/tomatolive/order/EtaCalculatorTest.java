package com.tomatolive.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.tomatolive.order.service.EtaCalculator;
import com.tomatolive.order.service.EtaCalculator.EtaEstimate;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class EtaCalculatorTest {

    private static final Instant NOW = Instant.parse("2026-12-25T12:00:00Z");
    private static final UUID RIDER_ID = UUID.randomUUID();
    private static final double REST_LAT = 17.4000;
    private static final double REST_LNG = 78.5000;
    private static final double DEST_LAT = 17.4200;
    private static final double DEST_LNG = 78.5200;

    private final EtaCalculator calculator = new EtaCalculator();

    @Test
    void computesPositiveDeterministicEtaForAssignedRiderWithFreshLocation() {
        EtaEstimate estimate = calculator.calculate(
                "PICKED_UP", RIDER_ID, 17.4020, 78.5040, NOW.minusSeconds(10),
                REST_LAT, REST_LNG, DEST_LAT, DEST_LNG, NOW);

        double expectedDistanceMeters = EtaCalculator.haversineMeters(17.4020, 78.5040, DEST_LAT, DEST_LNG);
        int expectedMinutes = (int) Math.ceil((expectedDistanceMeters / 1000.0) / 25.0 * 60.0);
        assertThat(estimate.available()).isTrue();
        assertThat(estimate.etaMinutes()).isEqualTo(expectedMinutes).isPositive();
    }

    @Test
    void reflectsChangesInRiderAndDeliveryDestinationCoordinates() {
        EtaEstimate closer = calculator.calculate(
                "PICKED_UP", RIDER_ID, 17.4190, 78.5190, NOW.minusSeconds(5),
                REST_LAT, REST_LNG, DEST_LAT, DEST_LNG, NOW);
        EtaEstimate farther = calculator.calculate(
                "PICKED_UP", RIDER_ID, 17.3500, 78.4500, NOW.minusSeconds(5),
                REST_LAT, REST_LNG, DEST_LAT, DEST_LNG, NOW);
        EtaEstimate movedDestination = calculator.calculate(
                "PICKED_UP", RIDER_ID, 17.4190, 78.5190, NOW.minusSeconds(5),
                REST_LAT, REST_LNG, 17.5000, 78.6000, NOW);

        assertThat(closer.available()).isTrue();
        assertThat(farther.available()).isTrue();
        assertThat(movedDestination.available()).isTrue();
        assertThat(farther.etaMinutes()).isGreaterThan(closer.etaMinutes());
        assertThat(movedDestination.etaMinutes()).isGreaterThan(closer.etaMinutes());
    }

    @Test
    void computesAccurateHaversineDistanceAcrossOneDegreeLatitude() {
        double distanceMeters = EtaCalculator.haversineMeters(0.0, 0.0, 1.0, 0.0);
        assertThat(distanceMeters).isCloseTo(111_194.9266, within(0.5));
        assertThat(EtaCalculator.haversineMeters(17.40, 78.50, 17.40, 78.50)).isZero();
    }

    @Test
    void usesDefaultSpeedAndHonorsConfiguredPositiveSpeed() {
        assertThat(EtaCalculator.DEFAULT_AVERAGE_SPEED_KMH).isEqualTo(25.0);
        EtaCalculator faster = new EtaCalculator(50.0);

        EtaEstimate normalEta = calculator.calculate(
                "PICKED_UP", RIDER_ID, 17.4000, 78.5000, NOW.minusSeconds(10),
                REST_LAT, REST_LNG, 17.4900, 78.5000, NOW);
        EtaEstimate fasterEta = faster.calculate(
                "PICKED_UP", RIDER_ID, 17.4000, 78.5000, NOW.minusSeconds(10),
                REST_LAT, REST_LNG, 17.4900, 78.5000, NOW);

        assertThat(normalEta.available()).isTrue();
        assertThat(fasterEta.available()).isTrue();
        assertThat(fasterEta.etaMinutes()).isLessThan(normalEta.etaMinutes());
    }

    @ParameterizedTest
    @ValueSource(doubles = {0.0, -10.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY})
    void rejectsNonPositiveOrNonFiniteSpeed(double invalidSpeed) {
        assertThatThrownBy(() -> new EtaCalculator(invalidSpeed))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void roundsUpwardToWholeMinutesAndNeverUsesZeroAsUnavailableSubstitute() {
        EtaEstimate tinyDistance = calculator.calculate(
                "PICKED_UP", RIDER_ID, 17.42001, 78.5200, NOW.minusSeconds(5),
                REST_LAT, REST_LNG, DEST_LAT, DEST_LNG, NOW);
        assertThat(tinyDistance.available()).isTrue();
        assertThat(tinyDistance.etaMinutes()).isEqualTo(1);

        EtaEstimate exactDestination = calculator.calculate(
                "PICKED_UP", RIDER_ID, DEST_LAT, DEST_LNG, NOW.minusSeconds(5),
                REST_LAT, REST_LNG, DEST_LAT, DEST_LNG, NOW);
        assertThat(exactDestination.available()).isTrue();
        assertThat(exactDestination.etaMinutes()).isZero();

        EtaEstimate unavailable = calculator.calculate(
                "READY", null, null, null, null,
                REST_LAT, REST_LNG, DEST_LAT, DEST_LNG, NOW);
        assertThat(unavailable.available()).isFalse();
        assertThat(unavailable.etaMinutes()).isNull();
    }

    @Test
    void returnsUnavailableWhenUnassignedOrRiderCoordinatesMissing() {
        assertUnavailable(calculator.calculate(
                "READY", null, 17.40, 78.50, NOW.minusSeconds(5),
                REST_LAT, REST_LNG, DEST_LAT, DEST_LNG, NOW));
        assertUnavailable(calculator.calculate(
                "PICKED_UP", RIDER_ID, null, 78.50, NOW.minusSeconds(5),
                REST_LAT, REST_LNG, DEST_LAT, DEST_LNG, NOW));
        assertUnavailable(calculator.calculate(
                "PICKED_UP", RIDER_ID, 17.40, null, NOW.minusSeconds(5),
                REST_LAT, REST_LNG, DEST_LAT, DEST_LNG, NOW));
    }

    @Test
    void enforcesSixtySecondFreshnessBoundaryUsingInjectedInstant() {
        EtaEstimate exactBoundary = calculator.calculate(
                "PICKED_UP", RIDER_ID, 17.4020, 78.5040, NOW.minusSeconds(60),
                REST_LAT, REST_LNG, DEST_LAT, DEST_LNG, NOW);
        assertThat(exactBoundary.available()).isTrue();
        assertThat(exactBoundary.etaMinutes()).isPositive();

        assertUnavailable(calculator.calculate(
                "PICKED_UP", RIDER_ID, 17.4020, 78.5040, NOW.minusSeconds(61),
                REST_LAT, REST_LNG, DEST_LAT, DEST_LNG, NOW));
        assertUnavailable(calculator.calculate(
                "PICKED_UP", RIDER_ID, 17.4020, 78.5040, NOW.plusSeconds(1),
                REST_LAT, REST_LNG, DEST_LAT, DEST_LNG, NOW));
        assertUnavailable(calculator.calculate(
                "PICKED_UP", RIDER_ID, 17.4020, 78.5040, null,
                REST_LAT, REST_LNG, DEST_LAT, DEST_LNG, NOW));
    }

    @Test
    void returnsUnavailableWhenDestinationOrRestaurantCoordinatesAreMissingOrInvalid() {
        assertUnavailable(calculator.calculate(
                "PICKED_UP", RIDER_ID, 17.40, 78.50, NOW.minusSeconds(5),
                null, REST_LNG, DEST_LAT, DEST_LNG, NOW));
        assertUnavailable(calculator.calculate(
                "PICKED_UP", RIDER_ID, 17.40, 78.50, NOW.minusSeconds(5),
                REST_LAT, null, DEST_LAT, DEST_LNG, NOW));
        assertUnavailable(calculator.calculate(
                "PICKED_UP", RIDER_ID, 17.40, 78.50, NOW.minusSeconds(5),
                REST_LAT, REST_LNG, null, DEST_LNG, NOW));
        assertUnavailable(calculator.calculate(
                "PICKED_UP", RIDER_ID, 17.40, 78.50, NOW.minusSeconds(5),
                REST_LAT, REST_LNG, DEST_LAT, null, NOW));
        assertUnavailable(calculator.calculate(
                "PICKED_UP", RIDER_ID, Double.NaN, 78.50, NOW.minusSeconds(5),
                REST_LAT, REST_LNG, DEST_LAT, DEST_LNG, NOW));
        assertUnavailable(calculator.calculate(
                "PICKED_UP", RIDER_ID, 17.40, Double.POSITIVE_INFINITY, NOW.minusSeconds(5),
                REST_LAT, REST_LNG, DEST_LAT, DEST_LNG, NOW));
        assertUnavailable(calculator.calculate(
                "PICKED_UP", RIDER_ID, 91.0, 78.50, NOW.minusSeconds(5),
                REST_LAT, REST_LNG, DEST_LAT, DEST_LNG, NOW));
        assertUnavailable(calculator.calculate(
                "PICKED_UP", RIDER_ID, 17.40, -181.0, NOW.minusSeconds(5),
                REST_LAT, REST_LNG, DEST_LAT, DEST_LNG, NOW));
        assertUnavailable(calculator.calculate(
                "PICKED_UP", RIDER_ID, 17.40, 78.50, NOW.minusSeconds(5),
                Double.NEGATIVE_INFINITY, REST_LNG, DEST_LAT, DEST_LNG, NOW));
        assertUnavailable(calculator.calculate(
                "PICKED_UP", RIDER_ID, 17.40, 78.50, NOW.minusSeconds(5),
                REST_LAT, REST_LNG, -90.1, DEST_LNG, NOW));
    }

    @ParameterizedTest
    @ValueSource(strings = {"DELIVERED", "CANCELLED"})
    void returnsUnavailableForTerminalOrderStatuses(String terminalStatus) {
        assertUnavailable(calculator.calculate(
                terminalStatus, RIDER_ID, 17.4020, 78.5040, NOW.minusSeconds(5),
                REST_LAT, REST_LNG, DEST_LAT, DEST_LNG, NOW));
    }

    private void assertUnavailable(EtaEstimate estimate) {
        assertThat(estimate.available()).isFalse();
        assertThat(estimate.etaMinutes()).isNull();
    }
}
