/**
 * Sealed Interface Pattern for Provider-Specific Response Handling
 *
 * Java 17 sealed interfaces provide compile-time guarantees that all provider
 * types are handled. If a new provider is added, the code won't compile until
 * all switch statements are updated.
 *
 * Benefits:
 * - Type safety at compile time
 * - No need for default cases in switch
 * - Clear API - all permitted types are visible
 * - Pattern matching for cleaner code
 */
package com.example.provider.api;

/**
 * Sealed interface representing a provider status response
 *
 * Only AirobotResponse and PassNFlyResponse can implement this interface.
 * Compiler enforces exhaustiveness in switch expressions.
 */
public sealed interface ProviderStatusResponse
    permits AirobotResponse, PassNFlyResponse {

    /**
     * Common method available on all provider responses
     */
    String getRequestId();
    String getStatus();
    Instant getTimestamp();
}

/**
 * Provider A (Airobot) specific response
 * Record provides immutability, equals/hashCode, toString for free
 */
public record AirobotResponse(
    String requestId,
    String status,
    Instant timestamp,
    List<AirobotPdfItem> pdfItems,
    AirobotMetadata metadata
) implements ProviderStatusResponse {

    @Override
    public String getRequestId() { return requestId; }

    @Override
    public String getStatus() { return status; }

    @Override
    public Instant getTimestamp() { return timestamp; }

    // Provider A specific nested types
    public record AirobotPdfItem(
        String documentId,
        String pdfUrl,
        String pdfKey,
        long travelerId
    ) {}

    public record AirobotMetadata(
        String providerBookingId,
        String confirmationNumber,
        boolean activationRequired
    ) {}
}

/**
 * Provider B (PassNFly) specific response
 */
public record PassNFlyResponse(
    String requestId,
    String status,
    Instant timestamp,
    List<PassNFlyDocument> documents,
    PassNFlyBooking booking
) implements ProviderStatusResponse {

    @Override
    public String getRequestId() { return requestId; }

    @Override
    public String getStatus() { return status; }

    @Override
    public Instant getTimestamp() { return timestamp; }

    // Provider B specific nested types
    public record PassNFlyDocument(
        String id,
        String url,
        String type,
        long passengerId
    ) {}

    public record PassNFlyBooking(
        String bookingReference,
        String status,
        boolean requiresManualProcessing
    ) {}
}

/**
 * Example: Using sealed interfaces with pattern matching
 */
public class ProviderResponseHandler {

    /**
     * Process provider response with compile-time type safety
     *
     * If we add a ThirdProviderResponse that implements ProviderStatusResponse,
     * this code won't compile until we handle it in the switch.
     */
    public DocumentList processResponse(ProviderStatusResponse response, DocumentSegment segment) {

        // Pattern matching with record patterns (Java 17+)
        return switch (response) {

            // Deconstruct AirobotResponse record inline
            case AirobotResponse(var requestId, var status, var timestamp, var pdfItems, var metadata) -> {
                logger.info("Processing Airobot response: {} with {} PDF items",
                           requestId, pdfItems.size());

                // Provider A specific logic
                yield extractAirobotDocuments(pdfItems, segment, metadata);
            }

            // Deconstruct PassNFlyResponse record inline
            case PassNFlyResponse(var requestId, var status, var timestamp, var documents, var booking) -> {
                logger.info("Processing PassNFly response: {} with {} documents",
                           requestId, documents.size());

                // Provider B specific logic
                yield extractPassNFlyDocuments(documents, segment, booking);
            }

            // No default case needed! Compiler ensures all cases covered.
            // If we add ThirdProviderResponse, compilation fails here.
        };
    }

    /**
     * Alternative: Simpler switch without record deconstruction
     */
    public String getProviderName(ProviderStatusResponse response) {
        return switch (response) {
            case AirobotResponse ignored -> "Provider A (Airobot)";
            case PassNFlyResponse ignored -> "Provider B (PassNFly)";
            // Again, no default needed - compiler guarantees exhaustiveness
        };
    }

    /**
     * Example: Conditional logic based on provider type
     */
    public boolean requiresFreshUrlRetrieval(ProviderStatusResponse response) {
        return switch (response) {
            case AirobotResponse ignored ->
                true;  // Airobot URLs can be dummy values, always fetch fresh

            case PassNFlyResponse ignored ->
                false;  // PassNFly URLs are stable, use cached data
        };
    }

    /**
     * Provider A specific document extraction
     */
    private DocumentList extractAirobotDocuments(
            List<AirobotPdfItem> pdfItems,
            DocumentSegment segment,
            AirobotMetadata metadata) {

        // Check if activation required
        if (metadata.activationRequired()) {
            throw new ValidationException("Passes not yet activated");
        }

        List<Document> documents = new ArrayList<>();

        for (AirobotPdfItem item : pdfItems) {
            // Three-layer validation
            if (!isValidUrl(item.pdfUrl())) {
                logger.warn("Skipping invalid PDF URL: {}", item.pdfUrl());
                continue;
            }

            // Build authenticated URL with key parameter
            String authenticatedUrl = item.pdfUrl() + "?key=" + item.pdfKey();

            documents.add(new Document(
                item.documentId(),
                authenticatedUrl,
                item.travelerId(),
                DocumentType.PDF
            ));
        }

        return new DocumentList(documents);
    }

    /**
     * Provider B specific document extraction
     */
    private DocumentList extractPassNFlyDocuments(
            List<PassNFlyDocument> documents,
            DocumentSegment segment,
            PassNFlyBooking booking) {

        // Check booking status
        if (booking.requiresManualProcessing()) {
            throw new BusinessException("Booking requires manual processing");
        }

        List<Document> result = new ArrayList<>();

        for (PassNFlyDocument doc : documents) {
            if (!isValidUrl(doc.url())) {
                continue;
            }

            result.add(new Document(
                doc.id(),
                doc.url(),
                doc.passengerId(),
                DocumentType.fromString(doc.type())
            ));
        }

        return new DocumentList(result);
    }

    // Helper methods...
    private boolean isValidUrl(String url) {
        return url != null && !url.isBlank() &&
               (url.startsWith("http://") || url.startsWith("https://")) &&
               !url.equals("Not available");
    }
}

/**
 * Benefits demonstrated:
 *
 * 1. Type Safety:
 *    - Compiler ensures all provider types are handled
 *    - No ClassCastException at runtime
 *    - Refactoring is safer
 *
 * 2. Pattern Matching:
 *    - Record deconstruction in switch
 *    - Cleaner than instanceof checks
 *    - Less boilerplate
 *
 * 3. API Clarity:
 *    - All permitted types visible in sealed interface
 *    - Clear contract: "these are the only providers"
 *    - Self-documenting code
 *
 * 4. Evolution Safety:
 *    - Adding new provider forces update of all switches
 *    - No hidden bugs from missing cases
 *    - Compiler guides refactoring
 */