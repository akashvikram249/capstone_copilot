package org.example.dashboard;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DashboardServerTest {
    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void servesDashboardAndHealthEndpoint() throws Exception {
        try (ExecutionService execution = new ExecutionService(Duration.ofMillis(20));
             DashboardServer server = new DashboardServer(0, execution)) {
            server.start();

            HttpResponse<String> page = get(server, "/");
            HttpResponse<String> health = get(server, "/api/health");

            assertEquals(200, page.statusCode());
            assertTrue(page.body().contains("Caseflow"));
            assertTrue(page.headers().firstValue("Content-Security-Policy").orElse("").contains("default-src 'self'"));
            assertEquals(200, health.statusCode());
            assertEquals("{\"status\":\"ok\"}", health.body());
        }
    }

    @Test
    void startsAndPollsRunAndRejectsBadRequests() throws Exception {
        try (ExecutionService execution = new ExecutionService(Duration.ofMillis(40));
             DashboardServer server = new DashboardServer(0, execution)) {
            server.start();
            URI base = URI.create("http://localhost:" + server.port());

            HttpResponse<String> started = client.send(
                    HttpRequest.newBuilder(base.resolve("/api/runs"))
                            .header("Content-Type", "application/x-www-form-urlencoded")
                            .POST(HttpRequest.BodyPublishers.ofString("caseId=TC-9&title=Saved+case&outcome=fail"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(202, started.statusCode());
            assertTrue(started.body().contains("\"status\":\"In Progress\""));
            String id = started.body().split("\"id\":\"")[1].split("\"")[0];

            Thread.sleep(100);
            HttpResponse<String> completed = get(server, "/api/runs/" + id);
            assertEquals(200, completed.statusCode());
            assertTrue(completed.body().contains("\"status\":\"Failed\""));
            assertTrue(completed.body().contains("Simulated UI assertion failed"));

            HttpResponse<String> invalid = client.send(
                    HttpRequest.newBuilder(base.resolve("/api/runs"))
                            .header("Content-Type", "application/x-www-form-urlencoded")
                            .POST(HttpRequest.BodyPublishers.ofString("caseId=TC-9&title=Saved+case&outcome=other"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, invalid.statusCode());
            assertTrue(invalid.body().contains("\"error\""));

            HttpResponse<String> missing = get(server, "/api/runs/missing");
            assertEquals(404, missing.statusCode());
            assertFalse(missing.body().isBlank());
        }
    }

    @Test
    void listsRunsNewestFirstWithMatchingDetailFieldsAndCustomLimit() throws Exception {
        try (ExecutionService execution = new ExecutionService(Duration.ofSeconds(30));
             DashboardServer server = new DashboardServer(0, execution)) {
            server.start();
            List<String> startedIds = new ArrayList<>();
            for (int index = 1; index <= 3; index++) {
                HttpResponse<String> started = postRun(server, "TC-" + index, "Case " + index, "pass");
                assertEquals(202, started.statusCode());
                startedIds.add(started.body().split("\"id\":\"")[1].split("\"")[0]);
            }

            HttpResponse<String> allRuns = get(server, "/api/runs");
            HttpResponse<String> newestRun = get(server, "/api/runs/" + startedIds.get(2));
            HttpResponse<String> limitedRuns = get(server, "/api/runs?limit=2");

            assertEquals(200, allRuns.statusCode());
            assertTrue(allRuns.body().startsWith("{\"runs\":["));
            assertTrue(allRuns.body().indexOf(startedIds.get(2)) < allRuns.body().indexOf(startedIds.get(1)));
            assertTrue(allRuns.body().indexOf(startedIds.get(1)) < allRuns.body().indexOf(startedIds.get(0)));
            assertEquals(2, countOccurrences(limitedRuns.body(), "\"id\":"));
            assertTrue(limitedRuns.body().contains(startedIds.get(2)));
            assertTrue(limitedRuns.body().contains(startedIds.get(1)));
            assertFalse(limitedRuns.body().contains(startedIds.get(0)));

            HttpResponse<String> oneRun = get(server, "/api/runs?limit=1");
            String listedRun = oneRun.body().substring(oneRun.body().indexOf('[') + 1, oneRun.body().lastIndexOf(']'));
            assertEquals(200, newestRun.statusCode());
            assertTrue(listedRun.contains("\"id\":\"" + startedIds.get(2) + "\""));
            assertTrue(listedRun.contains("\"caseId\":\"TC-3\""));
            assertTrue(listedRun.contains("\"title\":\"Case 3\""));
            for (String field : List.of("id", "caseId", "title", "status", "durationMs", "timestamp",
                    "failureDetails")) {
                assertTrue(newestRun.body().contains("\"" + field + "\":"));
                assertTrue(listedRun.contains("\"" + field + "\":"));
            }
        }
    }

    @Test
    void defaultsToAtMostTwentyRuns() throws Exception {
        try (ExecutionService execution = new ExecutionService(Duration.ofSeconds(30));
             DashboardServer server = new DashboardServer(0, execution)) {
            server.start();
            for (int index = 0; index < 21; index++) {
                assertEquals(202, postRun(server, "TC-" + index, "Case " + index, "pass").statusCode());
            }

            HttpResponse<String> response = get(server, "/api/runs");

            assertEquals(200, response.statusCode());
            assertEquals(20, countOccurrences(response.body(), "\"id\":"));
            assertTrue(response.body().contains("\"caseId\":\"TC-20\""));
            assertFalse(response.body().contains("\"caseId\":\"TC-0\""));
        }
    }

    @Test
    void rejectsInvalidRepeatedAndMalformedRunLimitsWithExactError() throws Exception {
        try (ExecutionService execution = new ExecutionService(Duration.ZERO);
             DashboardServer server = new DashboardServer(0, execution)) {
            server.start();
            String errorBody = "{\"error\":\"limit must be a whole number from 1 to 100.\"}";
            List<String> invalidPaths = List.of(
                    "/api/runs?limit=0",
                    "/api/runs?limit=101",
                    "/api/runs?limit=abc",
                    "/api/runs?limit=2.5",
                    "/api/runs?limit=1&limit=2",
                    "/api/runs?limit=%C3%28");

            for (String path : invalidPaths) {
                HttpResponse<String> response = get(server, path);
                assertEquals(400, response.statusCode(), path);
                assertEquals(errorBody, response.body(), path);
            }
        }
    }

    @Test
    void returnsEmptyRunEnvelopeAndCollectionMethodAllowHeader() throws Exception {
        try (ExecutionService execution = new ExecutionService(Duration.ZERO);
             DashboardServer server = new DashboardServer(0, execution)) {
            server.start();

            HttpResponse<String> empty = get(server, "/api/runs");
            HttpResponse<String> put = request(server, "PUT", "/api/runs", "");
            HttpResponse<String> delete = request(server, "DELETE", "/api/runs", "");

            assertEquals(200, empty.statusCode());
            assertEquals("{\"runs\":[]}", empty.body());
            for (HttpResponse<String> response : List.of(put, delete)) {
                assertEquals(405, response.statusCode());
                assertEquals("GET, POST", response.headers().firstValue("Allow").orElse(""));
            }
        }
    }

    @Test
    void returnsNotFoundForUnknownStaticPath() throws Exception {
        try (ExecutionService execution = new ExecutionService(Duration.ZERO);
             DashboardServer server = new DashboardServer(0, execution)) {
            server.start();
            HttpResponse<String> response = get(server, "/not-a-page");

            assertEquals(404, response.statusCode());
            assertTrue(response.body().contains("Not found"));
        }
    }

    private HttpResponse<String> get(DashboardServer server, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                URI.create("http://localhost:" + server.port() + path)).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postRun(DashboardServer server, String caseId, String title, String outcome)
            throws Exception {
        String body = "caseId=" + caseId + "&title=" + title.replace(" ", "+") + "&outcome=" + outcome;
        return request(server, "POST", "/api/runs", body);
    }

    private HttpResponse<String> request(DashboardServer server, String method, String path, String body)
            throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + server.port() + path))
                .method(method, body.isEmpty()
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static int countOccurrences(String value, String needle) {
        int count = 0;
        int index = 0;
        while ((index = value.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
    }
}
