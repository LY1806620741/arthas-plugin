# Demo

Minimal, self-contained examples that pair with the docs site.

## springboot-demo

A tiny Spring Boot 2.7 app used by the screenshots and walkthroughs on the GitHub Pages site.

```bash
mvn -f demo/springboot-demo/pom.xml spring-boot:run
curl -s localhost:8080/hello
curl -s localhost:8080/order/1 -H 'X-Trace-Id: aaaa-1'
```

`OrderService.load(long)` is the method used in the `mock` demos:

- `-b '#this.returnObj=new demo.DemoApplication$Order(1L,"MOCK-1",0.01)'` → body skipped, fake order returned
- `-a '#this.returnObj=null'` → real logic runs, return value replaced
- `--when '#trace.startsWith("aaaa")'` → routing by the trace id put into MDC by `OrderController`

`X-Trace-Id` is copied into SLF4J MDC under the key `traceId`, which is exactly what `v-trace` auto-detects.
