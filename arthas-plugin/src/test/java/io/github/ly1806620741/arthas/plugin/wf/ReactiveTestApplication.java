package io.github.ly1806620741.arthas.plugin.wf;

import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * 只放在 wf 包下的最小 WebFlux 应用：避免扫描到插件测试包里的其他 Spring 应用。
 */
@SpringBootApplication
public class ReactiveTestApplication {

    @RestController
    static class HelloController {
        @GetMapping("/wf/hello")
        public Mono<String> hello() {
            return Mono.just("wf-hello");
        }
    }
}
