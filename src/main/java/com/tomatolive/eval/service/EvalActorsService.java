package com.tomatolive.eval.service;

import com.tomatolive.auth.repository.UserRepository;
import com.tomatolive.auth.service.JwtTokenService;
import com.tomatolive.customer.repository.CustomerRepository;
import com.tomatolive.eval.dto.EvalActorsRequest;
import com.tomatolive.eval.dto.EvalActorsResponse;
import com.tomatolive.eval.dto.EvalActorsResponse.EvalActor;
import com.tomatolive.eval.dto.EvalActorsResponse.EvalRiderActor;
import com.tomatolive.order.repository.MenuItemRepository;
import com.tomatolive.restaurant.repository.RestaurantRepository;
import com.tomatolive.rider.repository.RiderRepository;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnProperty(name = "tomato.eval.actors-enabled", havingValue = "true")
public class EvalActorsService {

    private static final String ROLE_RIDER = "RIDER";
    private static final String ROLE_RESTAURANT = "RESTAURANT";
    private static final String ROLE_CUSTOMER = "CUSTOMER";
    private static final int EPHEMERAL_PASSWORD_BYTES = 32;
    private static final BigDecimal DEFAULT_PRIMARY_ITEM_PRICE = new BigDecimal("150.00");
    private static final BigDecimal DEFAULT_BEVERAGE_PRICE = new BigDecimal("60.00");

    private final UserRepository userRepository;
    private final CustomerRepository customerRepository;
    private final RestaurantRepository restaurantRepository;
    private final MenuItemRepository menuItemRepository;
    private final RiderRepository riderRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenService jwtTokenService;
    private final Clock clock;
    private final SecureRandom secureRandom = new SecureRandom();

    public EvalActorsService(
            UserRepository userRepository,
            CustomerRepository customerRepository,
            RestaurantRepository restaurantRepository,
            MenuItemRepository menuItemRepository,
            RiderRepository riderRepository,
            PasswordEncoder passwordEncoder,
            JwtTokenService jwtTokenService,
            Clock clock) {
        this.userRepository = userRepository;
        this.customerRepository = customerRepository;
        this.restaurantRepository = restaurantRepository;
        this.menuItemRepository = menuItemRepository;
        this.riderRepository = riderRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtTokenService = jwtTokenService;
        this.clock = clock;
    }

    @Transactional
    public EvalActorsResponse bootstrapActors(EvalActorsRequest request) {
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        String batchTag = UUID.randomUUID().toString().toLowerCase(Locale.ROOT);
        String passwordHash = passwordEncoder.encode(generateEphemeralPassword());
        double lat = request.near().lat();
        double lng = request.near().lng();
        int capacity = request.riderCapacity();

        List<EvalRiderActor> riders = new ArrayList<>(request.riders());
        for (int i = 0; i < request.riders(); i++) {
            UUID userId = UUID.randomUUID();
            UUID riderId = UUID.randomUUID();
            String email = "eval-rider-" + batchTag + "-" + i + "@eval.local";
            userRepository.insert(userId, email, passwordHash, ROLE_RIDER, now);
            riderRepository.insert(
                    riderId, userId, "Eval Rider " + i, capacity, true, lat, lng, now, now);
            riders.add(new EvalRiderActor(
                    riderId, userId, jwtTokenService.issueAccessToken(userId, ROLE_RIDER), capacity));
        }

        List<EvalActor> restaurants = new ArrayList<>(request.restaurants());
        for (int i = 0; i < request.restaurants(); i++) {
            UUID userId = UUID.randomUUID();
            UUID restaurantId = UUID.randomUUID();
            String email = "eval-restaurant-" + batchTag + "-" + i + "@eval.local";
            userRepository.insert(userId, email, passwordHash, ROLE_RESTAURANT, now);
            restaurantRepository.insert(restaurantId, userId, "Eval Restaurant " + i, lat, lng, now);
            menuItemRepository.insert(
                    UUID.randomUUID(), restaurantId, "Classic Dosa", DEFAULT_PRIMARY_ITEM_PRICE, true, now);
            menuItemRepository.insert(
                    UUID.randomUUID(), restaurantId, "Filter Coffee", DEFAULT_BEVERAGE_PRICE, true, now);
            restaurants.add(new EvalActor(
                    restaurantId, userId, jwtTokenService.issueAccessToken(userId, ROLE_RESTAURANT)));
        }

        List<EvalActor> customers = new ArrayList<>(request.customers());
        for (int i = 0; i < request.customers(); i++) {
            UUID userId = UUID.randomUUID();
            UUID customerId = UUID.randomUUID();
            String email = "eval-customer-" + batchTag + "-" + i + "@eval.local";
            userRepository.insert(userId, email, passwordHash, ROLE_CUSTOMER, now);
            customerRepository.insert(customerId, userId, "Eval Customer " + i, now);
            customers.add(new EvalActor(
                    customerId, userId, jwtTokenService.issueAccessToken(userId, ROLE_CUSTOMER)));
        }

        return new EvalActorsResponse(riders, restaurants, customers);
    }

    private String generateEphemeralPassword() {
        byte[] bytes = new byte[EPHEMERAL_PASSWORD_BYTES];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
