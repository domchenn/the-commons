package com.thecommons.backend.nlp;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.json.JsonMapper;

/** Explicit opt-in only: calls Bedrock and incurs inference charges. No database or web server. */
class BedrockExtractionEvaluationTest {
    record Example(String id, String description, List<String> names, String category,
            String location, Integer quantity, String lastUsed, Boolean shared, boolean reject) {}

    private Example[] loadExamples() throws Exception {
        var mapper = JsonMapper.builder().build();
        try (var input = getClass().getResourceAsStream("/nlp/extraction-examples.json")) {
            assertNotNull(input);
            return mapper.readValue(input, Example[].class);
        }
    }

    @Test void evaluationFixturesAreReadyWithoutAws() throws Exception {
        var examples = loadExamples();
        assertEquals(50, examples.length);
        var ids = new java.util.HashSet<String>();
        for (var example : examples) {
            assertTrue(ids.add(example.id()), "Duplicate case ID");
            assertFalse(example.description().isBlank());
            assertTrue(example.description().length() <= 2000);
            assertEquals(example.reject(), example.names().isEmpty());
            if (example.category() != null) assertTrue(ItemDraftParser.CATEGORIES.contains(example.category()));
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "commons.nlp.live", matches = "true")
    void evaluatesSyntheticInventoryDescriptions() throws Exception {
        var mapper = JsonMapper.builder().build();
        var examples = loadExamples();
        int limit = Integer.getInteger("commons.nlp.limit", examples.length);
        assertTrue(limit >= 1 && limit <= examples.length, "Limit must be between 1 and " + examples.length);
        String modelId = System.getProperty("commons.nlp.model", "amazon.nova-micro-v1:0");
        String region = System.getProperty("commons.nlp.region", "us-east-1");
        var model = new BedrockItemDescriptionModel(true, region, modelId);
        var parser = new ItemDraftParser();
        int matched = 0;
        int checked = 0;
        int invented = 0;
        int failedCases = 0;
        long start = System.nanoTime();
        try {
            for (int index = 0; index < limit; index++) {
                Example example = examples[index];
                ItemDraft actual = null;
                boolean abstained = false;
                try {
                    String response = model.extract(example.description());
                    if (example.reject()) {
                        var root = mapper.readTree(response);
                        String[] fields = {"name", "category", "location", "quantity", "lastUsed", "shared"};
                        abstained = root != null && root.isObject() && root.size() == fields.length;
                        for (String field : fields) {
                            abstained &= root != null && root.has(field) && root.get(field).isNull();
                        }
                    } else {
                        actual = parser.parse(response);
                    }
                } catch (NlpException error) {
                    // Stop on access, quota or provider errors rather than spending on more failed requests.
                    if (error.status().value() != 502) throw error;
                }
                if (example.reject() || actual == null) {
                    checked++;
                    if (example.reject() && abstained) matched++;
                    else {
                        failedCases++;
                        System.out.println("FAIL " + example.id() + ": unexpected acceptance/rejection");
                    }
                    continue;
                }
                Object[] expected = {example.names(), example.category(), example.location(),
                        example.quantity(), example.lastUsed(), example.shared()};
                Object[] values = {actual.name(), actual.category(), actual.location(),
                        actual.quantity(), actual.lastUsed(), actual.shared()};
                String[] fields = {"name", "category", "location", "quantity", "lastUsed", "shared"};
                boolean failed = false;
                for (int field = 0; field < fields.length; field++) {
                    if (expected[field] == null) {
                        if (values[field] != null) {
                            invented++;
                            failed = true;
                            System.out.println("FAIL " + example.id() + ": invented " + fields[field]);
                        }
                        continue;
                    }
                    checked++;
                    String actualName = actual.name() == null ? "" : actual.name();
                    boolean correct = field == 0
                            ? example.names().stream().anyMatch(name -> normalize(name).equals(normalize(actualName)))
                            : java.util.Objects.equals(expected[field], values[field]);
                    if (correct) matched++;
                    else {
                        failed = true;
                        // Print only synthetic case IDs and field names, never credential/provider errors.
                        System.out.println("FAIL " + example.id() + ": " + fields[field]);
                    }
                }
                if (failed) failedCases++;
            }
        } finally {
            model.close();
        }
        double accuracy = (double) matched / checked;
        System.out.printf(Locale.ROOT,
                "Model=%s region=%s cases=%d populated-field/rejection accuracy=%.2f%% failed cases=%d invented fields=%d mean latency=%.0fms%n",
                modelId, region, limit, accuracy * 100, failedCases, invented,
                (System.nanoTime() - start) / 1_000_000.0 / limit);
        assertEquals(0, invented, "Model filled fields that should have remained unknown");
        assertTrue(accuracy >= 0.95, "Initial quality target: at least 95% of populated fields/rejections");
    }

    private static String normalize(String value) {
        return value.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }
}
