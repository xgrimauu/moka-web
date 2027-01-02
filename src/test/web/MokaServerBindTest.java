package web;

import java.io.IOException;
import java.net.BindException;
import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static web.Routes.get;

class MokaServerBindTest {

    private static final int HELD_LOOPBACK_PORTS = 16;
    private static final int SERVERS = 3;
    private static final Duration CLIENT_TIMEOUT = Duration.ofSeconds(5);

    private static MokaServer startNamed(ServerConfig config, String name) throws IOException {
        return MokaServer.start(config, Router.of(Routes.of(get("/name", request -> Response.text(200, name)))));
    }

    private static void holdLoopbackPortsTheSystemHandsOutNext(List<ServerSocket> held) throws IOException {
        int lastHandedOut;
        try (ServerSocket probe = new ServerSocket(0)) {
            lastHandedOut = probe.getLocalPort();
        }
        for (int port = lastHandedOut + 1; port <= Math.min(lastHandedOut + HELD_LOOPBACK_PORTS, 65535); port++) {
            ServerSocket holder = new ServerSocket();
            held.add(holder);
            holder.setReuseAddress(false);
            try {
                holder.bind(new InetSocketAddress("127.0.0.1", port));
            } catch (BindException heldByAnotherProgram) {
                holder.close();
            }
        }
    }

    void testServerOnAnyPortIsReachedOnLoopbackWhileOtherSocketsHoldLoopbackPorts() throws Exception {
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(CLIENT_TIMEOUT).build()) {
            for (int index = 0; index < SERVERS; index++) {
                String name = "server-" + index;
                List<ServerSocket> held = new ArrayList<>();
                try {
                    holdLoopbackPortsTheSystemHandsOutNext(held);
                    try (MokaServer server = startNamed(ServerConfig.defaults().withPort(0), name)) {
                        HttpRequest request = HttpRequest.newBuilder(
                                        URI.create("http://127.0.0.1:" + server.port() + "/name"))
                                .timeout(CLIENT_TIMEOUT)
                                .build();
                        String answer = client.send(request, HttpResponse.BodyHandlers.ofString()).body();
                        assert answer.equals(name) : "port " + server.port() + " answered " + answer;
                    }
                } finally {
                    for (ServerSocket holder : held) {
                        holder.close();
                    }
                }
            }
        }
    }

    void testExplicitPortThatIsTakenFailsToStart() throws Exception {
        try (MokaServer holder = startNamed(ServerConfig.defaults().withPort(0), "holder")) {
            try (MokaServer second = startNamed(ServerConfig.defaults().withPort(holder.port()), "second")) {
                assert false : "second server started on taken port " + second.port();
            } catch (BindException expected) {
                assert expected.getMessage().contains("Address already in use") : expected.getMessage();
            }
        }
    }

    void testLoopbackHostOnAnyPortIsReachedOnlyOnLoopback() throws Exception {
        try (MokaServer server = startNamed(ServerConfig.defaults().withHost("127.0.0.1").withPort(0), "loopback")) {
            try (Socket onLoopback = new Socket()) {
                onLoopback.connect(new InetSocketAddress("127.0.0.1", server.port()), (int) CLIENT_TIMEOUT.toMillis());
            }
            for (InetAddress address : nonLoopbackIpv4Addresses()) {
                try (Socket elsewhere = new Socket()) {
                    elsewhere.connect(new InetSocketAddress(address, server.port()), (int) CLIENT_TIMEOUT.toMillis());
                    assert false : "reached on " + address.getHostAddress();
                } catch (ConnectException expected) {
                    assert expected.getMessage().contains("refused") : expected.getMessage();
                }
            }
        }
    }

    private static List<InetAddress> nonLoopbackIpv4Addresses() throws SocketException {
        return NetworkInterface.networkInterfaces()
                .filter(MokaServerBindTest::isUpAndNotLoopback)
                .flatMap(NetworkInterface::inetAddresses)
                .filter(address -> address instanceof Inet4Address)
                .toList();
    }

    private static boolean isUpAndNotLoopback(NetworkInterface networkInterface) {
        try {
            return networkInterface.isUp() && !networkInterface.isLoopback();
        } catch (SocketException unreadable) {
            throw new IllegalStateException(unreadable);
        }
    }
}
