package demo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Minimal Spring Boot app for the arthas-plugin demo.
 *
 * <pre>
 * mvn -f demo/springboot-demo/pom.xml spring-boot:run
 * curl 'http://127.0.0.1:8080/order/1' -H 'X-Trace-Id: aaaa-1'
 * </pre>
 */
@SpringBootApplication
public class DemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(DemoApplication.class, args);
    }

    @Bean
    public OrderService orderService() {
        return new OrderService();
    }

    /** The class we mock at runtime. */
    public static class OrderService {
        public Order load(long id) {
            return new Order(id, "REAL-" + id, 99.0);
        }
    }

    public static class Order {
        private final long id;
        private final String no;
        private final double amount;

        public Order(long id, String no, double amount) {
            this.id = id;
            this.no = no;
            this.amount = amount;
        }

        public long getId() {
            return id;
        }

        public String getNo() {
            return no;
        }

        public double getAmount() {
            return amount;
        }
    }

    @RestController
    static class OrderController {

        private final OrderService orderService;

        OrderController(OrderService orderService) {
            this.orderService = orderService;
        }

        /**
         * The demo endpoint. The trace id is copied into MDC under {@code traceId},
         * which is exactly what {@code mock}'s {@code #traceId} variable reads (opt in per rule with {@code --trace-id on}).
         */
        @GetMapping("/order/{id}")
        public ResponseEntity<Order> order(@PathVariable long id,
                @RequestHeader(value = "X-Trace-Id", required = false) String traceId) {
            if (traceId != null) {
                org.slf4j.MDC.put("traceId", traceId);
            }
            try {
                return new ResponseEntity<Order>(orderService.load(id), HttpStatus.OK);
            } finally {
                org.slf4j.MDC.remove("traceId");
            }
        }

        @GetMapping("/hello")
        public ResponseEntity<String> hello() {
            return new ResponseEntity<String>("hello from arthas-plugin demo", HttpStatus.OK);
        }
    }
}
