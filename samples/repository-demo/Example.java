package demo;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.GetMapping;

// Source-only fixture. Analyze with the prepared Petclinic dependency JARs.
class Person {
    String name;
}

class Customer extends Person {
    Long id;
    boolean active;
}

interface BaseRepository<T> extends JpaRepository<T, Long> {}

interface CustomerRepository extends BaseRepository<Customer> {
    List<Customer> findByNameStartingWithAndActiveTrue(String prefix);

    @Query("select c from Customer c where c.name = ?1")
    List<Customer> named(String name);

    @Modifying
    @Query(value = "delete from customer where name = ?1", nativeQuery = true)
    void erase(String name);

    List<Customer> findByAddress_City(String city);
}

@RestController
class CustomerController {
    private final CustomerRepository customers;
    CustomerController(CustomerRepository customers) {
        this.customers = customers;
    }

    @GetMapping("/customers")
    List<Customer> list() {
        customers.findById(1L);
        customers.named("Ann");
        customers.erase("Ann");
        customers.findByAddress_City("Shanghai");
        return customers.findByNameStartingWithAndActiveTrue("A");
    }
}
