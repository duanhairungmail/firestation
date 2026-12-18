package local.firestation.station;

import org.junit.jupiter.api.Test;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "station.manifest=target/missing-manifest-for-test")
class StartupTest {
    @Test
    void diagnosticsRemainAvailable(@Value("${local.server.port}") int port) throws Exception {
        var client = HttpClient.newHttpClient();
        var base = URI.create("http://127.0.0.1:" + port);
        var status = client.send(HttpRequest.newBuilder(base.resolve("/api/v1/station")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, status.statusCode());
        assertTrue(status.body().contains("CONFIG_INVALID"));
        var denied = client.send(HttpRequest.newBuilder(base.resolve("/api/v1/modules/smoke")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(404, denied.statusCode());
        var blocked = client.send(HttpRequest.newBuilder(base.resolve("/device/deviceinfo/list")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(503, blocked.statusCode());
    }

    @Test
    void missingManifestBlocksBusiness(@Autowired StationService service, @Autowired Installation site)
            throws Exception {
        Class.forName(site.driver());
        var driver = java.sql.DriverManager.getDriver(site.jdbcPrefix() + "localhost/station");
        assertEquals(site.driver(), driver.getClass().getName());
        assertEquals(StationService.State.CONFIG_INVALID, service.snapshot().state());
        assertTrue(service.snapshot().modules().isEmpty());
    }
}
