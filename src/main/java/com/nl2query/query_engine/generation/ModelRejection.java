package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.common.ApiException;

/** Only known model categories can reach the logs, query history and client. */
enum ModelRejection {
    MISSING_DATA("The model couldn't find the requested information in the available data. Try naming the records and fields you need."),
    MISSING_RELATIONSHIP("The model couldn't find an approved way to connect these records. Try asking about one group of records at a time."),
    UNSUPPORTED_CALCULATION("The model couldn't calculate that measure with the available definitions. Try asking for the underlying values or a simple total or average."),
    READ_ONLY("The model can only read data. Ask which records match your conditions or what you want to see."),
    OUT_OF_SCOPE("The model can answer questions about the connected business data. Ask for records, a count or a summary."),
    UNSPECIFIED("The model declined the question without giving a reason. Try asking for one result and naming the records and filters you need.");

    private final String message;

    // Stores the public message for a recognized model rejection.
    ModelRejection(String message) {
        this.message = message;
    }

    // Converts a model rejection code into the corresponding API error.
    static ApiException rejected(String reason) {
        for (var category : values()) {
            if (category.name().equals(reason)) return category.problem();
        }
        return UNSPECIFIED.problem();
    }

    // Creates the API error represented by this rejection.
    private ApiException problem() {
        return new ApiException(422, "REJECTED", "MODEL_" + name(), message);
    }
}
