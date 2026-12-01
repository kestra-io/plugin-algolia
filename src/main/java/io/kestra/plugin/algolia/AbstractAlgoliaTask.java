package io.kestra.plugin.algolia;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;

import com.algolia.api.SearchClient;
import com.algolia.config.ClientOptions;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import okhttp3.Authenticator;
import okhttp3.Credentials;

@SuperBuilder
@Getter
@NoArgsConstructor
public abstract class AbstractAlgoliaTask<T extends io.kestra.core.models.tasks.Output> extends Task implements RunnableTask<T> {
    @Schema(
        title = "Algolia Application ID",
        description = "Required; project Application ID from the Algolia dashboard."
    )
    @NotNull
    @PluginProperty(group = "main")
    protected Property<String> applicationId;

    @Schema(
        title = "Admin API Key",
        description = "Admin API Key used for search, indexing, and deletes; render from secrets."
    )
    @NotNull
    @PluginProperty(group = "main", secret = true)
    protected Property<String> apiKey;

    @Schema(
        title = "Proxy configuration",
        description = """
            Routes all Algolia calls through this proxy. Set `type: HTTP` (or `SOCKS`) together with `address` and `port`; \
            leaving `type` at its default `DIRECT` with an `address` set is rejected. \
            For an `HTTP` proxy, `username` and `password` are sent as Basic `Proxy-Authorization`; render them from secrets. \
            If only one of `username`/`password` is set, the other is sent as an empty string. SOCKS authentication is not supported."""
    )
    @PluginProperty(group = "connection")
    protected ProxyConfiguration proxy;

    protected SearchClient client(RunContext runContext) throws Exception {
        String rApplicationId = runContext.render(applicationId).as(String.class).orElseThrow();
        String rApiKeyValue = runContext.render(apiKey).as(String.class).orElseThrow();

        if (proxy == null) {
            return new SearchClient(rApplicationId, rApiKeyValue);
        }

        var rType = runContext.render(proxy.getType()).as(Proxy.Type.class).orElse(Proxy.Type.DIRECT);
        var rAddress = runContext.render(proxy.getAddress()).as(String.class).orElse(null);

        if (rType == Proxy.Type.DIRECT) {
            if (rAddress != null && !rAddress.isBlank()) {
                throw new IllegalArgumentException("proxy.address is set but proxy.type is DIRECT, so the proxy would be bypassed. Set 'proxy.type: HTTP' (or SOCKS).");
            }
            return new SearchClient(rApplicationId, rApiKeyValue);
        }

        if (rAddress == null || rAddress.isBlank()) {
            throw new IllegalArgumentException("A proxy address is required when proxy.type is " + rType + " (proxy.address).");
        }
        var rPort = runContext.render(proxy.getPort()).as(Integer.class)
            .orElseThrow(() -> new IllegalArgumentException("A proxy port is required when a proxy address is set (proxy.port)."));

        var rUsername = runContext.render(proxy.getUsername()).as(String.class).orElse(null);
        var rPassword = runContext.render(proxy.getPassword()).as(String.class).orElse(null);
        var withCredentials = rUsername != null || rPassword != null;

        if (withCredentials && rType != Proxy.Type.HTTP) {
            runContext.logger().warn("Proxy authentication is only supported for HTTP proxies; proxy.username and proxy.password are ignored for type {}.", rType);
        }

        var javaProxy = new Proxy(rType, InetSocketAddress.createUnresolved(rAddress, rPort));
        var options = ClientOptions.builder()
            .setRequesterConfig(requester -> requester.setHttpClientConfig(okHttp ->
            {
                okHttp.proxy(javaProxy);
                if (withCredentials && rType == Proxy.Type.HTTP) {
                    okHttp.proxyAuthenticator(basicProxyAuthenticator(rUsername, rPassword));
                }
            }))
            .build();

        return new SearchClient(rApplicationId, rApiKeyValue, options);
    }

    private static Authenticator basicProxyAuthenticator(String username, String password) {
        var credentials = Credentials.basic(username == null ? "" : username, password == null ? "" : password);
        return (route, response) ->
        {
            // Already tried with credentials: fail with an actionable message instead of looping on a 407.
            if (response.request().header("Proxy-Authorization") != null) {
                throw new IOException("Proxy rejected the credentials (407): check proxy.username and proxy.password");
            }
            return response.request().newBuilder().header("Proxy-Authorization", credentials).build();
        };
    }
}
