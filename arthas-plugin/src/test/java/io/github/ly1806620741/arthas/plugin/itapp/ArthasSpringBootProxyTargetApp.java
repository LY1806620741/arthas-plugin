package io.github.ly1806620741.arthas.plugin.itapp;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cglib.proxy.Enhancer;
import org.springframework.cglib.proxy.MethodInterceptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.slf4j.MDC;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.ArrayList;
import java.util.List;

@SpringBootApplication
public class ArthasSpringBootProxyTargetApp {

    public static void main(String[] args) {
        SpringApplication.run(ArthasSpringBootProxyTargetApp.class, args);
    }

    @org.springframework.context.annotation.Bean
    public CglibProxyTarget cglibProxyTarget() {
        Enhancer enhancer = new Enhancer();
        enhancer.setSuperclass(CglibProxyTarget.class);
        enhancer.setCallback((MethodInterceptor) (obj, method, args, proxy) -> proxy.invokeSuper(obj, args));
        return (CglibProxyTarget) enhancer.create();
    }


    @org.springframework.context.annotation.Bean
    public ParamTarget paramTarget() {
        return new ParamTarget();
    }

    @org.springframework.context.annotation.Bean
    public AnimalService animalService() {
        return new AnimalService();
    }

    @org.springframework.context.annotation.Bean
    public TraceTarget traceTarget() {
        return new TraceTarget();
    }

    @Controller
    static class SampleController {
        private final CglibProxyTarget cglibProxyTarget;
        private final ParamTarget paramTarget;
        private final AnimalService animalService;
        private final TraceTarget traceTarget;

        SampleController(CglibProxyTarget cglibProxyTarget, ParamTarget paramTarget, AnimalService animalService,
                TraceTarget traceTarget) {
            this.cglibProxyTarget = cglibProxyTarget;
            this.paramTarget = paramTarget;
            this.animalService = animalService;
            this.traceTarget = traceTarget;
        }

        @GetMapping("/sample")
        @ResponseBody
        public ResponseEntity<String> sample() {
            return new ResponseEntity<String>("sample", HttpStatus.OK);
        }

        @GetMapping("/mock/cglib/value")
        @ResponseBody
        public ResponseEntity<String> cglibValue() {
            return new ResponseEntity<String>(cglibProxyTarget.value(), HttpStatus.OK);
        }

        @GetMapping("/mock/cglib/debug-value")
        @ResponseBody
        public ResponseEntity<String> cglibDebugValue() {
            try {
                return new ResponseEntity<String>(cglibProxyTarget.value(), HttpStatus.OK);
            } catch (Throwable throwable) {
                String message = throwable.getClass().getName() + ":" + String.valueOf(throwable.getMessage());
                return new ResponseEntity<String>(message, HttpStatus.INTERNAL_SERVER_ERROR);
            }
        }

        @GetMapping("/mock/cglib/class-name")
        @ResponseBody
        public ResponseEntity<String> cglibClassName() {
            return new ResponseEntity<String>(cglibProxyTarget.getClass().getName(), HttpStatus.OK);
        }

        @GetMapping("/mock/controller/list")
        @ResponseBody
        public List<JsonUserPayload> controllerList() {
            List<JsonUserPayload> users = new ArrayList<JsonUserPayload>();
            users.add(new JsonUserPayload("origin", new JsonChildPayload("beijing")));
            return users;
        }

        @GetMapping("/mock/controller/generic-list-result")
        @ResponseBody
        public GenericListResult<JsonUserPayload> controllerGenericListResult() {
            GenericListResult<JsonUserPayload> result = new GenericListResult<JsonUserPayload>();
            result.code = "origin";
            result.items = new ArrayList<JsonUserPayload>();
            result.items.add(new JsonUserPayload("origin", new JsonChildPayload("beijing")));
            return result;
        }

        @GetMapping("/mock/param/echo")
        @ResponseBody
        public ResponseEntity<String> paramEcho(@RequestParam("name") String name) {
            return new ResponseEntity<String>(paramTarget.greet(name), HttpStatus.OK);
        }

        @GetMapping("/mock/animal")
        @ResponseBody
        public ResponseEntity<Animal> animal() {
            return new ResponseEntity<Animal>(animalService.loadAnimal(), HttpStatus.OK);
        }

        @RequestMapping("/conflict/**")
        @ResponseBody
        public ResponseEntity<String> conflict() {
            return new ResponseEntity<String>("app-route", HttpStatus.OK);
        }

        @GetMapping("/mock/trace/value")
        @ResponseBody
        public ResponseEntity<String> traceValue(@RequestParam(value = "trace", required = false) String trace) {
            if (trace != null) {
                MDC.put("traceId", trace);
            }
            try {
                return new ResponseEntity<String>(traceTarget.value(), HttpStatus.OK);
            } finally {
                MDC.remove("traceId");
            }
        }
    }

    public static class TraceTarget {
        public String value() {
            return "origin";
        }
    }

    public static class ParamTarget {
        public String greet(String name) {
            return "hello:" + name;
        }
    }

    public static class AnimalService {
        public Animal loadAnimal() {
            Animal animal = new Animal();
            animal.name = "origin";
            return animal;
        }
    }

    public static class Animal {
        public String name;
    }

    public static class Dog extends Animal {
        public String breed;
    }

    public static class CglibProxyTarget {
        public String value() {
            return "origin";
        }
    }

    public static class JsonUserPayload {
        public String name;
        public JsonChildPayload child;

        public JsonUserPayload() {
        }

        public JsonUserPayload(String name, JsonChildPayload child) {
            this.name = name;
            this.child = child;
        }
    }

    public static class JsonChildPayload {
        public String city;

        public JsonChildPayload() {
        }

        public JsonChildPayload(String city) {
            this.city = city;
        }
    }

    public static class GenericListResult<T> {
        public String code;
        public List<T> items;
    }
}



