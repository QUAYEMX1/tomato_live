package com.tomato.live.config;

import com.tomato.live.domain.Customer;
import com.tomato.live.domain.Restaurant;
import com.tomato.live.domain.Rider;
import com.tomato.live.repo.CustomerRepository;
import com.tomato.live.repo.RestaurantRepository;
import com.tomato.live.repo.RiderRepository;
import com.tomato.live.service.geo.LocationStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Seeds one demo restaurant, customer and rider so the API can be tried by hand
 * without calling /api/eval/actors. Eval actors are still the way to get mass data.
 */
@Component
public class DemoSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoSeeder.class);

    private final RestaurantRepository restaurantRepository;
    private final CustomerRepository customerRepository;
    private final RiderRepository riderRepository;
    private final LocationStore locationStore;
    private final TomatoProps props;

    public DemoSeeder(RestaurantRepository restaurantRepository, CustomerRepository customerRepository,
                      RiderRepository riderRepository, LocationStore locationStore, TomatoProps props) {
        this.restaurantRepository = restaurantRepository;
        this.customerRepository = customerRepository;
        this.riderRepository = riderRepository;
        this.locationStore = locationStore;
        this.props = props;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (restaurantRepository.count() == 0) {
            Restaurant restaurant = new Restaurant("rst_demo", "Tomato Demo Kitchen",
                    props.defaultLat(), props.defaultLng());
            restaurantRepository.save(restaurant);
            log.info("Seeded demo restaurant {}", restaurant.getId());
        }
        if (customerRepository.count() == 0) {
            customerRepository.save(new Customer("cus_demo", "Demo Customer",
                    props.defaultLat() + 0.02, props.defaultLng() + 0.02));
        }
        if (riderRepository.count() == 0) {
            Rider rider = new Rider();
            rider.setId("rdr_demo");
            rider.setName("Demo Rider");
            rider.setCapacity(2);
            rider.setOnline(true);
            rider.setLastSeenAt(Instant.now());
            riderRepository.save(rider);
            locationStore.update(rider.getId(), props.defaultLat() + 0.005, props.defaultLng() + 0.005, null);
            log.info("Seeded demo rider {}", rider.getId());
        }
    }
}
