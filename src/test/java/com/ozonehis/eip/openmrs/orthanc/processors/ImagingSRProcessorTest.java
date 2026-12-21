/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.openmrs.orthanc.processors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ozonehis.eip.openmrs.orthanc.RadiologyConcepts;
import com.ozonehis.eip.openmrs.orthanc.config.CursorStore;
import com.ozonehis.eip.openmrs.orthanc.config.OpenmrsConfig;
import com.ozonehis.eip.openmrs.orthanc.config.OrthancTokenProvider;
import com.ozonehis.eip.openmrs.orthanc.handlers.openmrs.OpenmrsDiagnosticReportHandler;
import com.ozonehis.eip.openmrs.orthanc.repository.ProcessedSRRepository;
import com.ozonehis.eip.openmrs.orthanc.repository.ProcessedStudyRepository;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.camel.Exchange;
import org.apache.camel.ProducerTemplate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Filing a radiology report (SR) against its order (UVL-EMR#1044): the order is recognised with
 * the same radiology concepts the worklist uses, and a missing Orthanc token does not stop the
 * report from being filed. A local HTTP server stands in for Orthanc and OpenMRS.
 */
class ImagingSRProcessorTest {

    private static final String INSTANCE = "11111111-22222222-33333333-44444444-55555555";

    private static final String SERIES = "66666666-77777777-88888888-99999999-aaaaaaaa";

    private static final String STUDY = "0dff9280-2375f586-1297870c-4cbd6d1c-527e36e5";

    private static final String PATIENT = "866f25bf-d930-4886-9332-75443047e38e";

    private static final String REPORT = "5b1f1e5e-7c4a-4c62-9a0b-4d1c2f3a6b7e";

    private static final String ORDER = "c0ffee00-1234-4abc-8def-0123456789ab";

    /** First 12 hex characters of the order uuid, as the worklist writes the AccessionNumber. */
    private static final String ACCESSION = "C0FFEE001234";

    /** Forearm X-ray: in the worklist's default list, missing from the list the SR step used to keep. */
    private static final String FOREARM_XRAY = "dac7eb20-d3af-4097-a399-2b1a9f3e0ae4";

    private final List<String> orthancTokens = new ArrayList<>();

    private String orderConcept = FOREARM_XRAY;

    private HttpServer server;

    private ProducerTemplate producer;

    private OpenmrsDiagnosticReportHandler reportHandler;

    private ProcessedSRRepository processedSRRepository;

    private ImagingSRProcessor processor;

    private Exchange exchange;

    @BeforeEach
    void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/instances/" + INSTANCE + "/simplified-tags", httpExchange -> {
            orthancTokens.add(httpExchange.getRequestHeaders().getFirst("token"));
            respond(httpExchange, "{\"SeriesDescription\":\"Forearm report\"}");
        });
        server.createContext("/openmrs/ws/fhir2/R4/ServiceRequest", httpExchange -> respond(
                httpExchange,
                "{\"entry\":[{\"resource\":{\"id\":\"" + ORDER + "\",\"code\":{\"coding\":[{\"code\":\""
                        + orderConcept + "\"}]}}}]}"));
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();

        producer = mock(ProducerTemplate.class);
        when(producer.requestBodyAndHeaders(eq("direct:orthanc-get-instance-route"), isNull(), anyMap(), eq(String.class)))
                .thenReturn("{\"ParentSeries\":\"" + SERIES + "\"}");
        when(producer.requestBodyAndHeaders(eq("direct:orthanc-get-series-by-id-route"), isNull(), anyMap(), eq(String.class)))
                .thenReturn("{\"MainDicomTags\":{\"Modality\":\"SR\"},\"ParentStudy\":\"" + STUDY + "\"}");
        when(producer.requestBodyAndHeaders(eq("direct:orthanc-get-study-by-id-route"), isNull(), anyMap(), eq(String.class)))
                .thenReturn("{\"MainDicomTags\":{\"AccessionNumber\":\"" + ACCESSION + "\"}}");

        exchange = mock(Exchange.class, RETURNS_DEEP_STUBS);
        when(exchange.getContext().createProducerTemplate()).thenReturn(producer);
        when(exchange.getMessage().getBody(String.class))
                .thenReturn("{\"Changes\":[{\"ChangeType\":\"NewInstance\",\"ResourceType\":\"Instance\",\"ID\":\""
                        + INSTANCE + "\"}],\"Last\":7}");

        ProcessedStudyRepository processedStudyRepository = mock(ProcessedStudyRepository.class);
        when(processedStudyRepository.findByOrthancStudyId(STUDY)).thenReturn(new String[] {PATIENT, REPORT});
        processedSRRepository = mock(ProcessedSRRepository.class);

        OpenmrsConfig openmrsConfig = new OpenmrsConfig();
        openmrsConfig.setOpenmrsUsername("user");
        openmrsConfig.setOpenmrsPassword("secret");
        openmrsConfig.setOpenmrsBaseUrl(base + "/openmrs");

        OrthancTokenProvider tokenProvider = mock(OrthancTokenProvider.class);
        when(tokenProvider.getToken()).thenReturn("a-token");

        reportHandler = mock(OpenmrsDiagnosticReportHandler.class);

        processor = new ImagingSRProcessor();
        processor.setOpenmrsDiagnosticReportHandler(reportHandler);
        processor.setProcessedStudyRepository(processedStudyRepository);
        processor.setProcessedSRRepository(processedSRRepository);
        processor.setOpenmrsConfig(openmrsConfig);
        processor.setOrthancTokenProvider(tokenProvider);
        processor.setCursorStore(mock(CursorStore.class));
        processor.setReportAuthorResolver(mock(ReportAuthorResolver.class));
        processor.setRadiologyConcepts(new RadiologyConcepts());
        ReflectionTestUtils.setField(processor, "orthancBaseUrl", base);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void shouldFileAReportAgainstItsOrderForAConceptTheWorklistSchedules() throws Exception {
        processor.process(exchange);

        verify(reportHandler)
                .updateDiagnosticReportWithSR(eq(producer), eq(PATIENT), anyString(), eq(FOREARM_XRAY), eq(ORDER), eq(INSTANCE));
        verify(processedSRRepository).save(INSTANCE);
        assertEquals(List.of("a-token"), orthancTokens, "Orthanc is asked with the token");
    }

    @Test
    void shouldFileAReportAgainstItsOrderForAMemberOfTheSharedConceptSet() throws Exception {
        String newExam = "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d";
        orderConcept = newExam;
        processor.setRadiologyConcepts(new RadiologyConcepts(
                null,
                null,
                "d4e5f6a7-b8c9-4d0e-8f1a-2b3c4d5e6f70",
                set -> Set.of(newExam),
                Duration.ofMinutes(10),
                Clock.systemUTC()));

        processor.process(exchange);

        verify(reportHandler)
                .updateDiagnosticReportWithSR(eq(producer), eq(PATIENT), anyString(), eq(newExam), eq(ORDER), eq(INSTANCE));
    }

    @Test
    void shouldFileAReportWithoutAnOrderWhenTheConceptIsNotARadiologyConcept() throws Exception {
        orderConcept = "fedcba98-7654-4321-8fed-cba987654321";

        processor.process(exchange);

        verify(reportHandler)
                .updateDiagnosticReportWithSR(eq(producer), eq(PATIENT), anyString(), isNull(), isNull(), eq(INSTANCE));
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldFileAReportWhenOrthancTokenAuthIsOff() throws Exception {
        // OAuth disabled: getToken() returns null, which Map.of and OkHttp both reject
        processor.setOrthancTokenProvider(new OrthancTokenProvider());

        processor.process(exchange);

        verify(reportHandler)
                .updateDiagnosticReportWithSR(eq(producer), eq(PATIENT), anyString(), eq(FOREARM_XRAY), eq(ORDER), eq(INSTANCE));
        verify(processedSRRepository).save(INSTANCE);
        assertEquals(1, orthancTokens.size(), "the SR content is still read");
        assertNull(orthancTokens.get(0), "no token header is sent");

        ArgumentCaptor<Map<String, Object>> headers = ArgumentCaptor.forClass(Map.class);
        verify(producer, atLeastOnce()).requestBodyAndHeaders(anyString(), isNull(), headers.capture(), eq(String.class));
        for (Map<String, Object> sent : headers.getAllValues()) {
            assertFalse(sent.containsKey("token"), "the Orthanc routes set the token themselves");
        }
    }

    private static void respond(HttpExchange httpExchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        httpExchange.getResponseHeaders().add("Content-Type", "application/json");
        httpExchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = httpExchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
