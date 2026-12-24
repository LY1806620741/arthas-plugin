package demo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * 最小 WebFlux 应用，用来演示 {@code mock --serve} 在 Netty 上开 Arthas 控制台入口。
 *
 * <pre>
 * mvn -f demo/webflux-demo/pom.xml spring-boot:run
 * curl 'http://127.0.0.1:8080/wf/hello'
 * </pre>
 */
@SpringBootApplication
public class WebFluxDemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(WebFluxDemoApplication.class, args);
    }

    @Bean
    public GreetingService greetingService() {
        return new GreetingService();
    }

    /** 可以被 mock 命令增强的目标类。 */
    public static class GreetingService {
        public String greet(String name) {
            return "real-" + name;
        }
    }

    @RestController
    static class GreetingController {

        private final GreetingService greetingService;

        GreetingController(GreetingService greetingService) {
            this.greetingService = greetingService;
        }

        @GetMapping(value = "/wf/hello", produces = MediaType.TEXT_PLAIN_VALUE)
        public Mono<String> hello() {
            return Mono.just("wf-hello");
        }

        @GetMapping(value = "/wf/greet", produces = MediaType.TEXT_PLAIN_VALUE)
        public Mono<String> greet(@RequestParam(value = "name", defaultValue = "arthas") String name) {
            return Mono.just(greetingService.greet(name));
        }
    }
}
