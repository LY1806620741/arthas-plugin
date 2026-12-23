package io.github.ly1806620741.arthas.plugin;

import com.alibaba.arthas.deps.org.slf4j.Logger;
import com.alibaba.arthas.deps.org.slf4j.LoggerFactory;
import com.taobao.arthas.core.command.model.EnhancerModelFactory;
import com.taobao.arthas.core.shell.command.AnnotatedCommand;
import com.taobao.arthas.core.shell.command.CommandProcess;
import com.taobao.arthas.core.util.affect.EnhancerAffect;
import com.taobao.middleware.cli.annotations.Description;
import com.taobao.middleware.cli.annotations.Name;
import com.taobao.middleware.cli.annotations.Option;
import com.taobao.middleware.cli.annotations.Summary;

@Name("springboot")
@Summary("Spring Boot toolkit for Arthas, including HTTP proxy route injection")
@Description("Examples:\n"
        + "  springboot --proxy-http\n"
        + "  springboot --proxy-http --route /arthas/** --target-port 8563\n"
        + "  springboot --proxy-http --encrypt --encrypt-key arthas --encrypt-iv 0123456789abcdef\n"
        + "  springboot --list\n"
        + "  springboot --remove --route /arthas/**\n"
        + "  springboot --remove-all\n")
public class SpringBootCommand extends AnnotatedCommand {

    private static final Logger logger = LoggerFactory.getLogger(SpringBootCommand.class);

    private boolean proxyHttp;
    private boolean listRoutes;
    private boolean remove;
    private boolean removeAll;
    private String routePattern = "/arthas/**";
    private String targetHost = "127.0.0.1";
    private int targetPort = 8563;
    private boolean encrypt;
    private String encryptKey = "arthas";
    private String encryptIv = "0123456789abcdef";

    @Option(longName = "proxy-http", flag = true)
    @Description("Inject a Spring MVC route that forwards /arthas/** to Arthas HTTP port")
    public void setProxyHttp(boolean proxyHttp) {
        this.proxyHttp = proxyHttp;
    }

    @Option(longName = "list", flag = true)
    @Description("List proxy routes injected by this plugin in the current JVM")
    public void setListRoutes(boolean listRoutes) {
        this.listRoutes = listRoutes;
    }

    @Option(longName = "remove", flag = true)
    @Description("Unregister the injected route for --route (default /arthas/**)")
    public void setRemove(boolean remove) {
        this.remove = remove;
    }

    @Option(longName = "remove-all", flag = true)
    @Description("Unregister every proxy route injected by this plugin")
    public void setRemoveAll(boolean removeAll) {
        this.removeAll = removeAll;
    }

    @Option(longName = "route")
    @Description("Injected Spring route pattern, default /arthas/**")
    public void setRoutePattern(String routePattern) {
        this.routePattern = routePattern;
    }

    @Option(longName = "target-host")
    @Description("Forward target host, default 127.0.0.1")
    public void setTargetHost(String targetHost) {
        this.targetHost = targetHost;
    }

    @Option(longName = "target-port")
    @Description("Forward target port, default 8563")
    public void setTargetPort(int targetPort) {
        this.targetPort = targetPort;
    }

    @Option(longName = "encrypt", flag = true)
    @Description("Encrypt proxied payload with AES/CBC/PKCS5Padding")
    public void setEncrypt(boolean encrypt) {
        this.encrypt = encrypt;
    }

    @Option(longName = "encrypt-key")
    @Description("AES key used when --encrypt is enabled, default arthas")
    public void setEncryptKey(String encryptKey) {
        this.encryptKey = encryptKey;
    }

    @Option(longName = "encrypt-iv")
    @Description("AES iv used when --encrypt is enabled, default 0123456789abcdef")
    public void setEncryptIv(String encryptIv) {
        this.encryptIv = encryptIv;
    }

    @Override
    public void process(CommandProcess process) {
        try {
            if (listRoutes) {
                java.util.List<String> routes = SpringHttpProxyInstaller.describeRoutes();
                if (routes.isEmpty()) {
                    process.end(0, "No injected proxy routes.");
                    return;
                }
                StringBuilder builder = new StringBuilder("Injected proxy routes:\n");
                for (String route : routes) {
                    builder.append("  ").append(route).append('\n');
                }
                com.taobao.arthas.core.command.model.EchoModel echoModel =
                        new com.taobao.arthas.core.command.model.EchoModel();
                echoModel.setContent(builder.toString());
                process.appendResult(echoModel);
                process.end(0, "Total: " + routes.size());
                return;
            }
            if (removeAll) {
                int removed = SpringHttpProxyInstaller.removeAll();
                process.end(0, removed == 0 ? "No injected proxy routes."
                        : "Removed " + removed + " proxy route(s).");
                return;
            }
            if (remove) {
                String pattern = SpringHttpProxyInstaller.SpringProxyConfig.normalizeRoute(routePattern);
                int removed = SpringHttpProxyInstaller.remove(pattern);
                process.end(0, removed == 0
                        ? "No injected proxy route for " + pattern + "."
                        : "Removed " + removed + " proxy route(s) for " + pattern + ".");
                return;
            }
            if (!proxyHttp) {
                process.end(-1, "No springboot action specified. Use --proxy-http, --list, --remove or --remove-all.");
                return;
            }
            SpringHttpProxyInstaller.SpringProxyConfig config = new SpringHttpProxyInstaller.SpringProxyConfig(
                    routePattern, targetHost, targetPort, encrypt, encryptKey, encryptIv);
            SpringHttpProxyInstaller.InstallResult installResult = SpringHttpProxyInstaller.install(config,
                    process.session() == null ? null : process.session().getInstrumentation());
            if (installResult.getInstalled() <= 0) {
                if (!installResult.getConflicts().isEmpty()) {
                    process.end(-1, String.join(" ", installResult.getConflicts()));
                    return;
                }
                process.end(-1, "No Spring Boot controllers found in current JVM.");
                return;
            }
            String message = "Route injected successfully: " + config.getRoutePattern() + " -> "
                    + config.getTargetHost() + ":" + config.getTargetPort();
            if (!installResult.getConflicts().isEmpty()) {
                message = message + " (" + String.join(" ", installResult.getConflicts()) + ")";
            }
            process.appendResult(EnhancerModelFactory.create(new EnhancerAffect(), true, message));
            process.end(0, message);
        } catch (Throwable e) {
            logger.warn("springboot command failed", e);
            String reason = e.getMessage() == null ? e.getClass().getName() : e.getMessage();
            process.end(-1, "springboot command failed: " + reason);
        }
    }
}

