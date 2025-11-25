/**
 * Queue Handler for Document Retrieval Retry System
 *
 * This handler processes failed document retrievals with automatic retry logic,
 * fresh data retrieval from provider APIs, and comprehensive validation.
 *
 * Pattern: CDI-based queue handler with dependency injection
 * Lifecycle: @RequestScoped (new instance per queue item)
 */
package com.example.document.handler;

import javax.enterprise.context.RequestScoped;
import javax.inject.Inject;

@RequestScoped
@QueueHandler(QueueType.SYSTEM_SEND_DOCUMENT_FAILURE)
public class DocumentFailureHandler extends AbstractQueueHandler {

    // CDI-injected dependencies
    @Inject private DocumentDAO documentDAO;
    @Inject private ProviderService providerService;
    @Inject private BusinessEventHandler businessEventHandler;
    @Inject private Logger logger;

    // Configuration constants
    private static final int MAX_RETRIES = 3;
    private static final int RETRY_DELAY_SECONDS = 30;

    /**
     * Main handler logic - called automatically by queue processing framework
     *
     * @param item Queue item containing metadata and customData
     * @param params Additional execution parameters
     * @return HandlerResult indicating success, failure, or postpone
     */
    @Override
    protected HandlerResult handleInternal(QueueItem item, Params params) {

        // 1. Check if max retries exceeded
        if (item.getPostponeCounter() >= MAX_RETRIES) {
            logger.error("Max retries exceeded for item: {}", item.getId());
            return createExpectedFailure("Max retries exceeded - moving to manual queue");
        }

        // 2. Retrieve document segment using customData pattern
        //    customData contains request UUID, avoiding need for new DAO methods
        String requestUuid = item.getCustomData();

        if (requestUuid == null || requestUuid.isBlank()) {
            logger.error("Missing customData (request UUID) for item: {}", item.getId());
            return createExpectedFailure("Invalid queue item - missing request UUID");
        }

        DocumentSegment segment = documentDAO.findByUuid(requestUuid);

        // 3. Handle transient failures (segment temporarily unavailable)
        if (segment == null) {
            logger.warn("Segment not found for UUID: {} - will retry", requestUuid);
            return createExpectedFailurePostponed(
                "Segment not found - retrying",
                RETRY_DELAY_SECONDS
            );
        }

        try {
            // 4. Call provider API for fresh document URLs
            //    Avoids issues with stale/dummy URLs from cached data
            logger.info("Retrieving fresh document URLs from provider: {}", segment.getProvider());

            ProviderStatusResponse response = providerService.getStatus(
                segment.getProviderBookingId(),
                segment.getProvider()
            );

            // 5. Extract documents using provider-specific logic (sealed interface)
            DocumentList documents = extractDocuments(response, segment);

            if (documents.isEmpty()) {
                logger.error("No valid documents found for segment: {}", segment.getId());
                return createExpectedFailurePostponed(
                    "No documents available - retrying",
                    RETRY_DELAY_SECONDS
                );
            }

            // 6. Validate and persist PDFs
            for (Document doc : documents.getDocuments()) {
                persistDocument(doc, segment);
            }

            logger.info("Successfully persisted {} documents for segment: {}",
                       documents.size(), segment.getId());

            return createSuccess("Documents retrieved and persisted successfully");

        } catch (ProviderException e) {
            // Transient provider error - retry
            logger.warn("Provider error for segment {}: {} - will retry",
                       segment.getId(), e.getMessage());

            return createExpectedFailurePostponed(
                "Provider error: " + e.getMessage(),
                RETRY_DELAY_SECONDS
            );

        } catch (ValidationException e) {
            // Permanent validation error - don't retry
            logger.error("Validation error for segment {}: {}",
                        segment.getId(), e.getMessage());

            return createExpectedFailure("Validation failed: " + e.getMessage());

        } catch (Exception e) {
            // Unexpected error - retry once more before giving up
            logger.error("Unexpected error for segment {}: {}",
                        segment.getId(), e.getMessage(), e);

            return createExpectedFailurePostponed(
                "Unexpected error: " + e.getMessage(),
                RETRY_DELAY_SECONDS
            );
        }
    }

    /**
     * Extract documents from provider response using sealed interface pattern
     * Provides compile-time guarantee that all provider types are handled
     */
    private DocumentList extractDocuments(ProviderStatusResponse response, DocumentSegment segment) {

        // Sealed interface with pattern matching (Java 17)
        // Compiler error if we add a new provider type but don't handle it here
        return switch (response) {
            case AirobotResponse(var data) ->
                extractDocumentsFromAirobot(data, segment);

            case PassNFlyResponse(var data) ->
                extractDocumentsFromPassNFly(data, segment);

            // No default case needed - compiler ensures exhaustiveness
        };
    }

    /**
     * Provider A: Fresh URL extraction from status response
     * This provider can return dummy URLs initially, so we always fetch fresh data
     */
    private DocumentList extractDocumentsFromAirobot(AirobotStatusData data, DocumentSegment segment) {

        List<Document> documents = new ArrayList<>();

        // Extract PDF URLs from provider response
        for (var item : data.getPdfItems()) {
            String url = item.getPdfUrl();

            // Three-layer validation (see ValidationLayers.java)
            if (!isValidUrl(url)) {
                logger.warn("Skipping invalid URL for segment {}: {}", segment.getId(), url);
                continue;
            }

            documents.add(new Document(
                item.getDocumentId(),
                url,
                segment.getTravelerId()
            ));
        }

        return new DocumentList(documents);
    }

    /**
     * Provider B: Uses cached segment data
     * This provider's URLs are more stable, so we can use cached data
     */
    private DocumentList extractDocumentsFromPassNFly(PassNFlyStatusData data, DocumentSegment segment) {

        // Deserialize cached segment data (stored during initial callback)
        SegmentResponse segmentResponse = deserialize(
            segment.getSerializedSegment(),
            SegmentResponse.class
        );

        List<Document> documents = new ArrayList<>();

        // Extract from cached data
        for (var pdf : segmentResponse.getPdfs()) {
            if (!isValidUrl(pdf.getUrl())) {
                continue;
            }

            documents.add(new Document(
                pdf.getDocumentId(),
                pdf.getUrl(),
                pdf.getTravelerId()
            ));
        }

        return new DocumentList(documents);
    }

    /**
     * Validate and persist a single document
     */
    private void persistDocument(Document doc, DocumentSegment segment) {

        // Download PDF from provider
        logger.info("Downloading PDF from URL: {}", doc.getUrl());

        byte[] pdfData = providerService.downloadPdf(
            doc.getUrl(),
            segment.getProvider()
        );

        // Validate download result (Layer 3 validation)
        if (pdfData == null || pdfData.length == 0) {
            throw new ValidationException("PDF download failed - null or empty data");
        }

        // Persist to database
        PdfRecord record = PdfRecord.builder()
            .documentId(doc.getDocumentId())
            .segmentId(segment.getId())
            .travelerId(doc.getTravelerId())
            .pdfData(pdfData)
            .createdAt(Instant.now())
            .build();

        documentDAO.persist(record);

        // Notify downstream systems
        businessEventHandler.notifyDocumentPersisted(
            segment.getOrderId(),
            doc.getDocumentId()
        );

        logger.info("Successfully persisted document: {}", doc.getDocumentId());
    }

    /**
     * URL validation - three layers of defense
     * See ValidationLayers.java for detailed implementation
     */
    private boolean isValidUrl(String url) {
        // Layer 1: Null/blank/placeholder check
        if (url == null || url.isBlank() || url.equals("Not available")) {
            return false;
        }

        // Layer 2: Protocol check
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return false;
        }

        return true;
        // Layer 3: Download result validation happens in persistDocument()
    }

    /**
     * Data classes for type safety
     */
    private record Document(String documentId, String url, long travelerId) {}
    private record DocumentList(List<Document> documents) {
        public boolean isEmpty() { return documents.isEmpty(); }
        public int size() { return documents.size(); }
        public List<Document> getDocuments() { return documents; }
    }
}