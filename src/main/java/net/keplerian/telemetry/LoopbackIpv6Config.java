package net.keplerian.telemetry;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;

import org.apache.catalina.connector.Connector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;

/**
 * server.address が IPv4 のループバック（127.0.0.1）のとき、IPv6 のループバック（::1）でも同じポートを待ち受ける。
 *
 * KSD の接続先は ws://localhost:8080/ksd で、Windows では localhost が先に ::1 へ解決される。
 * 127.0.0.1 だけで待ち受けると KSD（UE の WebSocket）は ::1 で拒否されてつながらない。
 * 0.0.0.0 にすると別の PC からも受けてしまうので、ループバックを両方とも開ける。
 */
@Component
public class LoopbackIpv6Config implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

    private static final Logger log = LoggerFactory.getLogger(LoopbackIpv6Config.class);

    private final String address;
    private final int port;

    public LoopbackIpv6Config(@Value("${server.address:}") String address, @Value("${server.port:8080}") int port) {
        this.address = address;
        this.port = port;
    }

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        if (!"127.0.0.1".equals(address.trim())) {
            return;
        }
        if (!isIpv6LoopbackAvailable()) {
            log.info("IPv6 loopback (::1) is not available; listening on 127.0.0.1 only");
            return;
        }
        Connector connector = new Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL);
        connector.setPort(port);
        connector.setProperty("address", "::1");
        factory.addAdditionalTomcatConnectors(connector);
        log.info("Also listening on [::1]:{}", port);
    }

    private static boolean isIpv6LoopbackAvailable() {
        try (ServerSocket socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress(InetAddress.getByName("::1"), 0));
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
