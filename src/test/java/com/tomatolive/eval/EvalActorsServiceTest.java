package com.tomatolive.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.auth.repository.UserRepository;
import com.tomatolive.auth.service.JwtTokenService;
import com.tomatolive.customer.repository.CustomerRepository;
import com.tomatolive.eval.dto.EvalActorsRequest;
import com.tomatolive.eval.dto.EvalActorsResponse;
import com.tomatolive.eval.service.EvalActorsService;
import com.tomatolive.order.repository.MenuItemRepository;
import com.tomatolive.restaurant.repository.RestaurantRepository;
import com.tomatolive.rider.repository.RiderRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.crypto.password.PasswordEncoder;

class EvalActorsServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-25T10:00:00Z");

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void exposesRequestedAndPersistedCapacityOnRidersOnly(int requestedCapacity) throws Exception {
        UserRepository userRepository = mock(UserRepository.class);
        CustomerRepository customerRepository = mock(CustomerRepository.class);
        RestaurantRepository restaurantRepository = mock(RestaurantRepository.class);
        MenuItemRepository menuItemRepository = mock(MenuItemRepository.class);
        RiderRepository riderRepository = mock(RiderRepository.class);
        PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
        JwtTokenService jwtTokenService = mock(JwtTokenService.class);

        when(passwordEncoder.encode(anyString())).thenReturn("hashed-ephemeral-password");
        when(jwtTokenService.issueAccessToken(any(UUID.class), anyString())).thenReturn("stub-token");

        EvalActorsService service = new EvalActorsService(
                userRepository,
                customerRepository,
                restaurantRepository,
                menuItemRepository,
                riderRepository,
                passwordEncoder,
                jwtTokenService,
                Clock.fixed(FIXED_NOW, ZoneOffset.UTC));

        EvalActorsRequest request = new EvalActorsRequest(
                1, 1, 1, new EvalActorsRequest.Location(17.385, 78.4867), requestedCapacity);

        EvalActorsResponse response = service.bootstrapActors(request);
        JsonNode json = new ObjectMapper().valueToTree(response);

        verify(riderRepository).insert(
                any(UUID.class),
                any(UUID.class),
                anyString(),
                eq(requestedCapacity),
                anyBoolean(),
                anyDouble(),
                anyDouble(),
                any(),
                any());

        JsonNode rider = json.get("riders").get(0);
        assertThat(rider.has("id")).isTrue();
        assertThat(rider.has("user_id")).isTrue();
        assertThat(rider.has("token")).isTrue();
        assertThat(rider.has("capacity")).isTrue();
        assertThat(rider.get("capacity").asInt()).isEqualTo(requestedCapacity);

        JsonNode restaurant = json.get("restaurants").get(0);
        assertThat(restaurant.has("id")).isTrue();
        assertThat(restaurant.has("user_id")).isTrue();
        assertThat(restaurant.has("token")).isTrue();
        assertThat(restaurant.has("capacity")).isFalse();

        JsonNode customer = json.get("customers").get(0);
        assertThat(customer.has("id")).isTrue();
        assertThat(customer.has("user_id")).isTrue();
        assertThat(customer.has("token")).isTrue();
        assertThat(customer.has("capacity")).isFalse();
    }
}
