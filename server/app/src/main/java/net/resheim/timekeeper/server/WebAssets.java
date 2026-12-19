package net.resheim.timekeeper.server;

import io.vertx.core.Handler;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Public bundled asset URLs are bound to one installed build. */
@ApplicationScoped
class WebAssets {
    static final String PREFIX = "/_web-assets/";
    private static final String CACHE = "public, max-age=31536000, immutable";
    private static final String VERSIONED = WebAssets.class.getName() + ".versioned";
    private static final String RESOURCES = "/META-INF/resources";
    private static final Pattern REFERENCE = Pattern.compile(
            "(\\b(?:src|href|data-timekeeper-entry)=\")((?:\\./|/(?:web|mobile|admin)/)[^\"?#]+\\.(?:js|css|svg|png|ico|woff2?))(\")");
    private static final Pattern ASSET = Pattern.compile("/(?:web|mobile|admin)/[a-zA-Z0-9_./-]+\\.[a-zA-Z0-9]+$");

    @Inject ServerInfo server;
    @ConfigProperty(name = "quarkus.http.enable-compression", defaultValue = "false") boolean compressionEnabled;
    @ConfigProperty(name = "quarkus.http.compress-media-types", defaultValue = "text/html") List<String> compressMediaTypes;

    void routes(@Observes Router router) {
        String root = PREFIX + server.assetVersion();
        Map<String, String> shells = Map.of(
                "/web/", "/web/index.html", "/web/index.html", "/web/index.html",
                "/web/project-report.html", "/web/project-report.html",
                "/web/task-provider-callback.html", "/web/task-provider-callback.html",
                "/mobile/", "/mobile/index.html", "/mobile/index.html", "/mobile/index.html",
                "/admin/", "/admin/index.html", "/admin/index.html", "/admin/index.html");
        shells.forEach((path, resource) -> {
            Handler<RoutingContext> handler = shell(resource, root);
            router.get(path).order(-50).handler(handler);
            router.head(path).order(-50).handler(handler);
        });
        router.route(PREFIX + "*").order(-100).handler(context -> serveAsset(context, root));
        router.routeWithRegex("/(?:web|mobile|admin)/.+").order(-50).handler(context -> {
            if (Boolean.TRUE.equals(context.get(VERSIONED))) {
                // Rerouting resets routing-context header handlers. Register on
                // the final route, after the ordinary static-cache filter.
                context.addHeadersEndHandler(ignored -> {
                    int status = context.response().getStatusCode();
                    context.response().putHeader("Cache-Control", status == 200 || status == 206 || status == 304 ? CACHE : "no-store");
                });
            }
            context.next();
        });
    }

    private Handler<RoutingContext> shell(String resource, String root) {
        final String html;
        try (var input = WebAssets.class.getResourceAsStream(RESOURCES + resource)) {
            if (input == null) throw new IllegalStateException("Missing bundled web shell " + resource);
            html = versionedHtml(new String(input.readAllBytes(), StandardCharsets.UTF_8), resource, root);
        } catch (IOException failure) {
            throw new IllegalStateException("Could not read web shell " + resource, failure);
        }
        Buffer content = Buffer.buffer(html, "UTF-8");
        String tag = "W/\"" + JsonValues.hash(html) + "\"";
        return context -> {
            var response = context.response().putHeader("Content-Type", "text/html; charset=UTF-8")
                    .putHeader("Cache-Control", "no-cache").putHeader("ETag", tag);
            if (compressionEnabled && compressMediaTypes.contains("text/html")) {
                // Quarkus initially marks responses as identity encoded. Allow
                // its HTTP server to negotiate compression for this public shell.
                response.headers().remove("Content-Encoding");
                response.putHeader("Vary", "Accept-Encoding");
            }
            String previous = context.request().getHeader("If-None-Match");
            if (previous != null && Arrays.stream(previous.split(",")).map(String::strip)
                    .anyMatch(value -> value.equals("*") || value.equals(tag) || value.equals(tag.substring(2)))) {
                response.setStatusCode(304).end();
            } else if (context.request().method() == HttpMethod.HEAD) {
                response.putHeader("Content-Length", Integer.toString(content.length())).end();
            } else {
                response.end(content);
            }
        };
    }

    static String versionedHtml(String html, String resource, String root) {
        String directory = resource.substring(0, resource.lastIndexOf('/') + 1);
        return REFERENCE.matcher(html).replaceAll(match -> {
            String path = match.group(2);
            if (path.startsWith("./")) path = directory + path.substring(2);
            return Matcher.quoteReplacement(match.group(1) + root + path + match.group(3));
        }).replaceFirst("<html(?=\\s|>)", Matcher.quoteReplacement("<html data-timekeeper-assets=\"" + root + "\""));
    }

    private void serveAsset(RoutingContext context, String root) {
        String path = context.normalizedPath();
        if (!path.startsWith(root + "/")) {
            context.response().setStatusCode(410).putHeader("Cache-Control", "no-store").end();
            return;
        }
        String original = path.substring(root.length());
        if (!ASSET.matcher(original).matches() || original.contains("/.") || original.endsWith(".html")
                || WebAssets.class.getResource(RESOURCES + original) == null) {
            context.response().setStatusCode(404).putHeader("Cache-Control", "no-store").end();
            return;
        }
        if (context.request().method() != HttpMethod.GET && context.request().method() != HttpMethod.HEAD) {
            context.response().setStatusCode(405).putHeader("Allow", "GET, HEAD").end();
            return;
        }
        // Let the existing Quarkus static handler serve the file, including
        // range and negotiated encoding behavior. Its response keeps the
        // versioned URL as the browser's module and cache identity.
        context.put(VERSIONED, true);
        context.reroute(original);
    }
}
