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

    @Bean
    public AnimalService animalService() {
        return new AnimalService();
    }

    /** The class we mock at runtime. */
    public static class OrderService {
        public Order load(long id) {
            return new Order(id, "REAL-" + id, 99.0);
        }

        /** Takes an object argument, so {@code -j ... -b '#this.params[0]=#json'} has something real to patch. */
        public Order save(Order order) {
            return new Order(order.getId(), order.getNo() + "-saved", order.getAmount());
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

    /** 多态接口：mock 时用 {@code -j '{"@type":"...Dog", ...}'} 指定真实实现。 */
    public interface Animal {
        String getName();
    }

    public static class Dog implements Animal {
        private String name;
        private String breed;

        public Dog() {
        }

        public Dog(String name, String breed) {
            this.name = name;
            this.breed = breed;
        }

        @Override
        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getBreed() {
            return breed;
        }

        public void setBreed(String breed) {
            this.breed = breed;
        }
    }

    public static class Cat implements Animal {
        private String name;
        private boolean indoor;

        public Cat() {
        }

        @Override
        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public boolean isIndoor() {
            return indoor;
        }

        public void setIndoor(boolean indoor) {
            this.indoor = indoor;
        }
    }

    /** 外层容器也带 {@code @type} 的两层多态示例。 */
    public static class AnimalResult {
        private String code;
        private java.util.List<Animal> items;

        public AnimalResult() {
        }

        public String getCode() {
            return code;
        }

        public void setCode(String code) {
            this.code = code;
        }

        public java.util.List<Animal> getItems() {
            return items;
        }

        public void setItems(java.util.List<Animal> items) {
            this.items = items;
        }
    }

    public static class AnimalService {
        public Animal load() {
            return new Dog("real-dog", "unknown");
        }

        public AnimalResult loadAll() {
            AnimalResult result = new AnimalResult();
            result.setCode("REAL");
            java.util.List<Animal> items = new java.util.ArrayList<Animal>();
            items.add(new Dog("real-dog", "unknown"));
            Cat cat = new Cat();
            cat.setName("real-cat");
            cat.setIndoor(true);
            items.add(cat);
            result.setItems(items);
            return result;
        }
    }

    @RestController
    static class AnimalController {

        private final AnimalService animalService;

        AnimalController(AnimalService animalService) {
            this.animalService = animalService;
        }

        @GetMapping("/animal")
        public ResponseEntity<Animal> animal() {
            return new ResponseEntity<Animal>(animalService.load(), HttpStatus.OK);
        }

        @GetMapping("/animal/list")
        public ResponseEntity<AnimalResult> animalList() {
            return new ResponseEntity<AnimalResult>(animalService.loadAll(), HttpStatus.OK);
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
         * which is exactly what {@code mock}'s {@code #traceId} variable reads (opt in per rule with {@code --trace-id}).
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

        /** Feeds {@code OrderService#save(Order)} so the object-argument examples are observable over HTTP. */
        @GetMapping("/order/save")
        public ResponseEntity<Order> orderSave(@org.springframework.web.bind.annotation.RequestParam long id,
                @org.springframework.web.bind.annotation.RequestParam String no,
                @org.springframework.web.bind.annotation.RequestParam double amount) {
            return new ResponseEntity<Order>(orderService.save(new Order(id, no, amount)), HttpStatus.OK);
        }

        @GetMapping("/hello")
        public ResponseEntity<String> hello() {
            return new ResponseEntity<String>("hello from arthas-plugin demo", HttpStatus.OK);
        }
    }
}
