/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.openmrs.orthanc.processors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ozonehis.eip.openmrs.orthanc.config.OrthancTokenProvider;
import com.ozonehis.eip.openmrs.orthanc.handlers.openmrs.OpenmrsAttachmentHandler;
import com.ozonehis.eip.openmrs.orthanc.handlers.openmrs.OpenmrsObsHandler;
import com.ozonehis.eip.openmrs.orthanc.handlers.openmrs.OpenmrsDiagnosticReportHandler;
import com.ozonehis.eip.openmrs.orthanc.models.obs.Attachment;
import com.ozonehis.eip.openmrs.orthanc.repository.ProcessedStudyRepository;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.apache.camel.Exchange;
import org.apache.camel.Processor;
import org.apache.camel.ProducerTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Orthanc's /changes REST feed does not report study deletions (confirmed by
 * live testing) - an earlier processor that listened for a "Deletion" change
 * event was removed since Orthanc never actually emits one.
 *
 * This processor instead periodically re-checks every study we've previously
 * tracked in eip_processed_orthanc_study by doing a lightweight existence
 * check (GET /studies/{id}) against Orthanc. If a study no longer exists,
 * its corresponding result Observation and attachment are deleted and the
 * tracking record is removed, keeping the two systems in sync.
 *
 * A study counts as gone only on positive proof of absence (UVL-EMR#1044):
 * a 404, or - since Orthanc's authorization plugin answers 403, never 404,
 * for a study it does not have - a 4xx confirmed by Orthanc's study list
 * (GET /studies) answering 200 without the study. A 5xx, a network error or
 * a study list that cannot be read deletes nothing; the study is checked
 * again at the next run.
 */
@Slf4j
@Component
public class OrphanedStudyCleanupProcessor implements Processor {

    @Autowired
    private ProcessedStudyRepository processedStudyRepository;

    @Autowired
    private OpenmrsDiagnosticReportHandler openmrsDiagnosticReportHandler;

    @Autowired
    private OrthancTokenProvider orthancTokenProvider;

    @Autowired
    private OpenmrsAttachmentHandler openmrsAttachmentHandler;

    @Autowired
    private OpenmrsObsHandler openmrsObsHandler;

    @org.springframework.beans.factory.annotation.Value("${eip.attachment.concept}")
    private String attachmentConceptId;

    @Value("${orthanc.baseUrl:http://orthanc:8042}")
    private String orthancBaseUrl;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final OkHttpClient httpClient = new OkHttpClient();

    @Override
    public void process(Exchange exchange) {
        try (ProducerTemplate producerTemplate = exchange.getContext().createProducerTemplate()) {
            List<ProcessedStudyRepository.TrackedStudy> tracked = processedStudyRepository.findAllTracked();
            log.debug("Orphaned study cleanup: checking {} tracked studies", tracked.size());

            StudyList studyList = new StudyList();
            int deletedCount = 0;
            for (ProcessedStudyRepository.TrackedStudy entry : tracked) {
                String orthancStudyId = entry.orthancStudyId;
                String patientUuid = entry.patientUuid;
                String diagnosticReportUuid = entry.diagnosticReportUuid;

                if (isGoneFromOrthanc(orthancStudyId, studyList)) {
                    log.info("Orthanc study {} no longer exists - cleaning up result Observation {} and any linked attachments",
                        orthancStudyId, diagnosticReportUuid);
                    try {
                        if (diagnosticReportUuid != null && !diagnosticReportUuid.isEmpty()) {
                            openmrsDiagnosticReportHandler.deleteResult(diagnosticReportUuid);
                        }
                        deleteAttachmentsForStudy(producerTemplate, patientUuid, orthancStudyId);
                        processedStudyRepository.delete(orthancStudyId);
                        deletedCount++;
                    } catch (Exception e) {
                        log.error("Failed to clean up orphaned study {}: {}", orthancStudyId, e.getMessage());
                    }
                }
            }

            if (deletedCount > 0) {
                log.info("Orphaned study cleanup: removed {} stale DiagnosticReport(s)", deletedCount);
            }

        } catch (Exception e) {
            log.error("Error during orphaned study cleanup: {}", e.getMessage());
        }
    }

    /**
     * Finds and deletes any OpenMRS attachments whose comment references the
     * given (now-deleted) Orthanc study ID. Attachment comments contain the
     * Stone viewer URL with an orthancId= query parameter matching the study.
     */
    private void deleteAttachmentsForStudy(ProducerTemplate producerTemplate, String patientUuid, String orthancStudyId) {
        try {
            List<Attachment> patientAttachments =
                    openmrsObsHandler.getObsByPatientUUIDAndConceptUUID(producerTemplate, patientUuid, attachmentConceptId);
            for (Attachment attachment : patientAttachments) {
                String comment = attachment.getComment();
                if (comment != null && comment.contains(orthancStudyId)) {
                    try {
                        openmrsAttachmentHandler.deleteAttachment(attachment.getUuid());
                    } catch (Exception e) {
                        log.warn("Failed to delete attachment {} for study {}: {}",
                            attachment.getUuid(), orthancStudyId, e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Failed to search attachments for orphaned study {}: {}", orthancStudyId, e.getMessage());
        }
    }

    /**
     * True only on positive proof that Orthanc no longer has the study (UVL-EMR#1044):
     * <ul>
     * <li>2xx: the study exists.</li>
     * <li>404: the study is gone.</li>
     * <li>5xx or no answer: Orthanc is down, starting or overloaded - that says nothing
     * about the study, so it is kept and checked again at the next run.</li>
     * <li>any other answer (401, 403, ...): with token auth, Orthanc's authorization plugin
     * answers 403 "Unknown resource" for a study it does not have, but also for a refused
     * or expired token. Only Orthanc's study list can tell the two apart: the study is gone
     * when GET /studies answers 200 with a readable list that does not contain it. The
     * plugin never filters that list - a token without access to every label, a resource
     * token or no token gets 403 for it, not a shorter list - so a refused token fails the
     * confirmation too and nothing is deleted.</li>
     * </ul>
     */
    private boolean isGoneFromOrthanc(String orthancStudyId, StudyList studyList) {
        int status = existenceCheck(orthancStudyId);
        if (status == 404) {
            return true;
        }
        if (status >= 200 && status < 300) {
            return false;
        }
        if (status < 0) {
            return false; // no answer, already logged
        }
        if (status >= 500) {
            log.warn("Orthanc answered {} for study {} - assuming it still exists (fail safe)",
                status, orthancStudyId);
            return false;
        }
        Set<String> listed = studyList.get();
        if (listed == null) {
            log.warn("Orthanc answered {} for study {} and its study list could not be read - assuming it still exists (fail safe)",
                status, orthancStudyId);
            return false;
        }
        if (listed.contains(orthancStudyId)) {
            log.warn("Orthanc answered {} for study {} but still lists it - keeping it",
                status, orthancStudyId);
            return false;
        }
        log.info("Orthanc answered {} for study {} and no longer lists it - treating it as deleted",
            status, orthancStudyId);
        return true;
    }

    /**
     * Lightweight existence check - HEAD is not supported by Orthanc's REST API
     * for this route, so we use GET but discard the body. Returns the HTTP
     * status, or -1 when Orthanc could not be asked.
     */
    private int existenceCheck(String orthancStudyId) {
        try {
            Request request = OrthancTokenProvider.withToken(
                    new Request.Builder().url(orthancBaseUrl + "/studies/" + orthancStudyId),
                    orthancTokenProvider.getToken())
                .get()
                .build();
            try (Response response = httpClient.newCall(request).execute()) {
                return response.code();
            }
        } catch (Exception e) {
            log.warn("Could not check existence of study {}: {} - assuming it still exists (fail safe)",
                orthancStudyId, e.getMessage());
            return -1; // fail safe: don't delete on network error
        }
    }

    /**
     * Orthanc's study ids (GET /studies), read at most once per run and only when a study
     * needs confirming. Null when the list could not be read: not 200, no answer, or not a
     * JSON array of ids. The tracking table stores the Orthanc study id, not the
     * StudyInstanceUID, so /tools/lookup and a /tools/find by StudyInstanceUID cannot be
     * used; /tools/find is also narrowed by the plugin to the caller's labels, where an empty
     * answer would not prove anything. One GET /studies is a single query, so it cannot miss
     * a study the way paging can while studies are added or deleted.
     */
    private class StudyList {

        private boolean read;

        private Set<String> ids;

        Set<String> get() {
            if (!read) {
                read = true;
                ids = fetch();
            }
            return ids;
        }

        private Set<String> fetch() {
            try {
                Request request = OrthancTokenProvider.withToken(
                        new Request.Builder().url(orthancBaseUrl + "/studies"),
                        orthancTokenProvider.getToken())
                    .get()
                    .build();
                try (Response response = httpClient.newCall(request).execute()) {
                    if (response.code() != 200 || response.body() == null) {
                        log.warn("Orthanc answered {} for its study list", response.code());
                        return null;
                    }
                    JsonNode list = MAPPER.readTree(response.body().string());
                    if (list == null || !list.isArray()) {
                        log.warn("Orthanc's study list is not a JSON array");
                        return null;
                    }
                    Set<String> result = new HashSet<>();
                    for (JsonNode id : list) {
                        if (!id.isTextual()) {
                            log.warn("Orthanc's study list holds something other than study ids");
                            return null;
                        }
                        result.add(id.asText());
                    }
                    return result;
                }
            } catch (Exception e) {
                log.warn("Could not read Orthanc's study list: {}", e.getMessage());
                return null;
            }
        }
    }
}
