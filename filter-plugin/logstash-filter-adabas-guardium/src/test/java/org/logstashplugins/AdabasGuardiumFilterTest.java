package org.logstashplugins;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.logstash.plugins.ConfigurationImpl;
import org.logstash.plugins.ContextImpl;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.ibm.guardium.universalconnector.commons.GuardConstants;
import com.softwareag.adabas.auditing.logstash.AdabasGuardiumFilter;
import com.softwareag.adabas.auditing.logstash.Constants;

import co.elastic.logstash.api.Configuration;
import co.elastic.logstash.api.Context;
import co.elastic.logstash.api.Event;
import co.elastic.logstash.api.FilterMatchListener;

public class AdabasGuardiumFilterTest {

    private static final String SOURCE_FIELD = "adabas-auditing";

    /*
     * The events of the input plug-in adabas_auditing_input for the AUD messages in its test resources
     * (samples), as JSON.
     */
    /** Current AUD layout: L6 read and A1 update of ISN 478, buffers in separate records. */
    private static final Path READ_UPDATE = Path.of("src/test/resources/events/aud-17010-7-read-update-20261112.json");
    /** Older AUD layout: five L1 reads, buffers in the base record. */
    private static final Path READS = Path.of("src/test/resources/events/aud-8171-1-reads-20261111.json");

    private final AdabasGuardiumFilter filter = newFilter("test-id", SOURCE_FIELD);
    private final TestMatchListener matchListener = new TestMatchListener();

    @Test
    public void mapsOneRecordPerAuditedCommand() throws IOException {
        List<JsonObject> records = records(filter(READ_UPDATE));

        Assertions.assertEquals(2, records.size());
        Assertions.assertEquals(2, matchListener.getMatchCount());

        JsonObject read = records.getFirst();
        Assertions.assertEquals("17010", read.get("dbName").getAsString());
        Assertions.assertEquals("01000101", read.get("sessionId").getAsString());
        Assertions.assertTrue(read.get("exception").isJsonNull());
        assertTime(LocalDateTime.of(2026, 11, 12, 10, 27, 38), read);

        JsonObject accessor = read.getAsJsonObject("accessor");
        Assertions.assertEquals("UKSTAD", accessor.get("dbUser").getAsString()); // NATUID empty, SECUID
        Assertions.assertEquals("Adabas", accessor.get("serverType").getAsString());
        Assertions.assertEquals("Adabas native audit", accessor.get("dbProtocol").getAsString());
        Assertions.assertEquals("AUDIT", accessor.get("serviceName").getAsString());

        JsonObject sentence = sentence(read);
        Assertions.assertEquals("L6", sentence.get("verb").getAsString());
        JsonObject file = sentence.getAsJsonArray("objects").get(0).getAsJsonObject();
        Assertions.assertEquals("EMPL", file.get("name").getAsString());
        Assertions.assertEquals("FILE", file.get("type").getAsString());
        // format buffer AA,8,A,AE,20,A,AJ,20,A. from the buffers record (SUB-TYPE 3)
        Assertions.assertEquals("[\"PERSONNEL-ID\",\"NAME\",\"CITY\"]", fields(read));

        JsonObject update = records.get(1);
        Assertions.assertEquals("01400101", update.get("sessionId").getAsString());
        Assertions.assertEquals("A1", sentence(update).get("verb").getAsString());
        Assertions.assertEquals("[\"PERSONNEL-ID\",\"NAME\",\"CITY\"]", fields(update));
    }

    static Stream<Arguments> samples() {
        return Stream.of(
                Arguments.of(READ_UPDATE, "17010", List.of("L6", "A1"), "[\"PERSONNEL-ID\",\"NAME\",\"CITY\"]"),
                // AB has no element in the GFFT, so the short name stays
                Arguments.of(READS, "8171", List.of("L1", "L1", "L1", "L1", "L1"), "[\"PERSONNEL-ID\",\"AB\"]"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("samples")
    public void mapsEveryCommandOfTheSample(Path sample, String dbName, List<String> verbs, String fields)
            throws IOException {
        Collection<Event> results = filter(sample);
        List<JsonObject> records = records(results);

        Assertions.assertEquals(verbs.size(), records.size());
        Assertions.assertEquals(verbs.size(), matchListener.getMatchCount());
        for (int i = 0; i < records.size(); i++) {
            Assertions.assertEquals(dbName, records.get(i).get("dbName").getAsString());
            Assertions.assertEquals(verbs.get(i), sentence(records.get(i)).get("verb").getAsString());
        }
        Assertions.assertEquals(fields, fields(records.getFirst()));
        for (Event e : results) {
            Assertions.assertNull(e.getField(SOURCE_FIELD), "raw message is not passed on");
            Assertions.assertEquals(SOURCE_FIELD, e.getField("type"));
            Assertions.assertNull(e.getField("tags"));
        }
    }

    static Stream<Arguments> eventsWithoutCommand() {
        return Stream.of(
                Arguments.of("source field is no map", SOURCE_FIELD, "no audited command"),
                Arguments.of("source field is a number", SOURCE_FIELD, 17010L),
                Arguments.of("source field is a list", SOURCE_FIELD, List.of("general")),
                Arguments.of("no source field", "message", "other input"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("eventsWithoutCommand")
    public void passesEventWithoutCommandUnchanged(String description, String field, Object value) {
        Event e = event(field, value);
        Collection<Event> results = filter(e);

        Assertions.assertEquals(1, results.size());
        Assertions.assertEquals(value, e.getField(field));
        Assertions.assertNull(e.getField(GuardConstants.GUARDIUM_RECORD_FIELD_NAME));
        Assertions.assertNull(e.getField("tags"));
        Assertions.assertEquals(0, matchListener.getMatchCount());
    }

    static Stream<Arguments> eventsThatAreTagged() {
        return Stream.of(
                Arguments.of("message the input could not parse",
                        Map.of("parseError", "java.lang.IllegalStateException: ...", "message", "5NnCyA=="),
                        Constants.LOGSTASH_TAG_PARSE_ERROR),
                Arguments.of("record the input could not parse",
                        Map.of("source", Map.of("databaseId", 17010L), "notParsed", "no GFFT"),
                        Constants.LOGSTASH_TAG_RECORD_NOT_PARSED),
                // the input could not parse it: tagged as such, even with the section general
                Arguments.of("message the input could not parse, with general",
                        Map.of("general", Map.of(), "parseError", "error", "notParsed", "no GFFT"),
                        Constants.LOGSTASH_TAG_PARSE_ERROR),
                Arguments.of("record the input could not parse, with general",
                        Map.of("general", Map.of(), "notParsed", "no GFFT"),
                        Constants.LOGSTASH_TAG_RECORD_NOT_PARSED),
                Arguments.of("status",
                        Map.of("source", Map.of("sender", "AUDIT"), "status", Map.of("responseCode", 0L)),
                        Constants.LOGSTASH_TAG_SKIP_NOT_COMMAND),
                Arguments.of("record of a replicated file",
                        Map.of("source", Map.of("fileName", "EMPL"), "data", Map.of("AA", "50005800")),
                        Constants.LOGSTASH_TAG_SKIP_NOT_COMMAND),
                Arguments.of("section general is no map", Map.of("general", "text"),
                        Constants.LOGSTASH_TAG_SKIP_NOT_COMMAND),
                Arguments.of("empty map", Map.of(), Constants.LOGSTASH_TAG_SKIP_NOT_COMMAND));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("eventsThatAreTagged")
    public void tagsEventThatIsNoCommand(String description, Map<String, Object> audit, String tag) {
        Event e = event(SOURCE_FIELD, audit);
        Collection<Event> results = filter(e);

        Assertions.assertEquals(1, results.size());
        Assertions.assertNull(e.getField(GuardConstants.GUARDIUM_RECORD_FIELD_NAME));
        Assertions.assertNotNull(e.getField(SOURCE_FIELD), "event is passed on");
        Assertions.assertEquals(List.of(tag), e.getField("tags"));
        Assertions.assertEquals(0, matchListener.getMatchCount());
    }

    @Test
    public void mapsCommandWithoutBaseRecord() {
        // the base record was not parsed: the input passes the format buffer that follows without general
        Event e = event(SOURCE_FIELD, Map.of("source", Map.of("databaseId", 17010L, "fileName", "EMPL"),
                "fileFields", Map.of("AA", "PERSONNEL-ID"), "buffers", Map.of("FORMATBUFFER", "AA.")));
        JsonObject record = records(filter(e)).getFirst();

        Assertions.assertNull(e.getField("tags"));
        Assertions.assertEquals("17010", record.get("dbName").getAsString());
        Assertions.assertEquals(1, matchListener.getMatchCount());
    }

    /** An NC field that is SQL null: the input passes it as null in data and before. */
    @Test
    public void mapsCommandWithAnSqlNullField() throws IOException {
        Event e = events(READS).getFirst();
        e.setField("[" + SOURCE_FIELD + "][data][BIRTH]", null);
        e.setField("[" + SOURCE_FIELD + "][before]", Collections.singletonMap("BIRTH", null));
        e.setField("[" + SOURCE_FIELD + "][buffers][FORMATBUFFER]", "AA,AH.");
        JsonObject record = records(filter(e)).getFirst();

        Assertions.assertNull(e.getField("tags"));
        Assertions.assertEquals("[\"PERSONNEL-ID\",\"BIRTH\"]", fields(record));
        Assertions.assertEquals(1, matchListener.getMatchCount());
    }

    @Test
    public void mapsResponseCodeToException() throws IOException {
        Event e = events(READS).getFirst();
        e.setField("[" + SOURCE_FIELD + "][request][RSPCODE]", 3L);
        JsonObject record = records(filter(e)).getFirst();

        JsonObject exception = record.getAsJsonObject("exception");
        Assertions.assertEquals("SQL_ERROR", exception.get("exceptionTypeId").getAsString());
        Assertions.assertEquals("Response Code 3(0) received.", exception.get("description").getAsString());
        Assertions.assertEquals("L1 with ISN 1", exception.get("sqlString").getAsString());
    }

    static Stream<Arguments> brokenFields() {
        return Stream.of(
                Arguments.of("request", "CMDID"),
                Arguments.of("client", "NATUID"),
                Arguments.of("clientLuw", "HOST-NAME"),
                Arguments.of("source", "fileName"),
                Arguments.of("buffers", "FORMATBUFFER"),
                Arguments.of("general", "TIMESTAMP"));
    }

    @ParameterizedTest(name = "{1} in {0}")
    @MethodSource("brokenFields")
    public void tagsCommandThatCannotBeMapped(String section, String key) {
        // a value whose text cannot be read: the mapping fails, the event is passed on with a tag
        Object broken = new Object() {
            @Override
            public String toString() {
                throw new IllegalStateException("broken value");
            }
        };
        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("general", Map.of());
        audit.put(section, Map.of(key, broken));
        List<String> tags = new ArrayList<>();
        Event e = eventWithField(audit, tags);

        Collection<Event> results = filter(e);

        Assertions.assertEquals(1, results.size());
        Assertions.assertEquals(List.of(Constants.LOGSTASH_TAG_MAPPING_ERROR), tags);
        Assertions.assertEquals(0, matchListener.getMatchCount());
    }

    @ParameterizedTest(name = "source {0}")
    @ValueSource(strings = { "audit", "adabas", SOURCE_FIELD })
    public void mapsEventsOfTheConfiguredSourceField(String source) throws IOException {
        AdabasGuardiumFilter otherFilter = newFilter("other-id", source);
        List<Event> events = new ArrayList<>();
        for (Event e : events(READS)) {
            events.add(event(source, e.getField(SOURCE_FIELD)));
        }
        // an event of the default source field is not mapped by a filter of another source field
        Event other = event(SOURCE_FIELD.equals(source) ? "other" : SOURCE_FIELD, Map.of("general", Map.of()));
        events.add(other);

        Collection<Event> results = otherFilter.filter(events, matchListener);

        Assertions.assertEquals(6, results.size());
        Assertions.assertEquals(5, matchListener.getMatchCount());
        for (Event e : events.subList(0, 5)) {
            Assertions.assertEquals(source, e.getField("type"));
            Assertions.assertNull(e.getField(source));
            Assertions.assertNotNull(e.getField(GuardConstants.GUARDIUM_RECORD_FIELD_NAME));
        }
        Assertions.assertNull(other.getField(GuardConstants.GUARDIUM_RECORD_FIELD_NAME));
        Assertions.assertNull(other.getField("type"));
    }

    @Test
    public void keepsTheOrderOfMixedEvents() throws IOException {
        List<Event> commands = events(READ_UPDATE);
        Event status = event(SOURCE_FIELD, Map.of("status", Map.of("responseCode", 0L)));
        Event parseError = event(SOURCE_FIELD, Map.of("parseError", "error"));
        Event otherInput = event("message", "other input");
        List<Event> events = List.of(status, commands.get(0), parseError, otherInput, commands.get(1));

        List<Event> results = new ArrayList<>(filter.filter(events, matchListener));

        Assertions.assertEquals(events.size(), results.size());
        for (int i = 0; i < events.size(); i++) {
            Assertions.assertSame(events.get(i), results.get(i), "event " + i + " in its place");
        }
        Assertions.assertEquals(2, matchListener.getMatchCount());
        Assertions.assertEquals(List.of(Constants.LOGSTASH_TAG_SKIP_NOT_COMMAND), status.getField("tags"));
        Assertions.assertEquals(List.of(Constants.LOGSTASH_TAG_PARSE_ERROR), parseError.getField("tags"));
        Assertions.assertNull(otherInput.getField("tags"));
        Assertions.assertNotNull(commands.get(0).getField(GuardConstants.GUARDIUM_RECORD_FIELD_NAME));
        Assertions.assertNotNull(commands.get(1).getField(GuardConstants.GUARDIUM_RECORD_FIELD_NAME));
    }

    @Test
    public void noEventsNoOutput() {
        Assertions.assertTrue(filter.filter(Collections.emptyList(), matchListener).isEmpty());
        Assertions.assertEquals(0, matchListener.getMatchCount());
    }

    @Test
    public void configurationOfThePlugin() {
        Assertions.assertEquals("test-id", filter.getId());
        Assertions.assertEquals(Collections.singletonList(AdabasGuardiumFilter.SOURCE_CONFIG), filter.configSchema());
        Assertions.assertEquals("source", AdabasGuardiumFilter.SOURCE_CONFIG.name());
        Assertions.assertEquals(SOURCE_FIELD, AdabasGuardiumFilter.SOURCE_CONFIG.defaultValue());
    }

    private static final List<String> TAGS = List.of(Constants.LOGSTASH_TAG_SKIP_NOT_COMMAND,
            Constants.LOGSTASH_TAG_RECORD_NOT_PARSED, Constants.LOGSTASH_TAG_PARSE_ERROR,
            Constants.LOGSTASH_TAG_MAPPING_ERROR);

    @Test
    public void everyCaseHasItsOwnTag() {
        Assertions.assertEquals(TAGS.size(), new HashSet<>(TAGS).size(), "tags are distinct: " + TAGS);
    }

    static Stream<String> tags() {
        return TAGS.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("tags")
    public void readmeDocumentsEveryTag(String tag) throws IOException {
        String readme = Files.readString(Path.of("README.md"));
        Assertions.assertTrue(readme.contains("`" + tag + "`"), "README documents " + tag);
    }

    @Test
    public void versionIsAValidGemVersion() throws IOException {
        String version = Files.readString(Path.of("VERSION")).trim();
        Assertions.assertTrue(version.matches("\\d+\\.\\d+\\.\\d+"), "VERSION " + version + " is major.minor.patch");
    }

    /** An event that holds the value as it is, which a Logstash event would convert. */
    private static Event eventWithField(Object value, List<String> tags) {
        return (Event) Proxy.newProxyInstance(Event.class.getClassLoader(), new Class<?>[] { Event.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "getField" -> SOURCE_FIELD.equals(args[0]) ? value : null;
                    case "tag" -> {
                        tags.add((String) args[0]);
                        yield null;
                    }
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "test event";
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static AdabasGuardiumFilter newFilter(String id, String sourceField) {
        Configuration config = new ConfigurationImpl(Collections.singletonMap("source", sourceField));
        Context context = new ContextImpl(null, null);
        return new AdabasGuardiumFilter(id, config, context);
    }

    private Collection<Event> filter(Path events) throws IOException {
        return filter.filter(events(events), matchListener);
    }

    private Collection<Event> filter(Event e) {
        return filter.filter(Collections.singletonList(e), matchListener);
    }

    private static Event event(String field, Object value) {
        Event e = new org.logstash.Event();
        e.setField(field, value);
        return e;
    }

    /** The events of the input in the JSON file, with whole numbers as Long like in Logstash. */
    @SuppressWarnings("unchecked")
    private static List<Event> events(Path file) throws IOException {
        List<Event> events = new ArrayList<>();
        for (JsonElement element : JsonParser.parseString(Files.readString(file)).getAsJsonArray()) {
            events.add(new org.logstash.Event((Map<String, Object>) toJava(element)));
        }
        return events;
    }

    private static Object toJava(JsonElement element) {
        if (element.isJsonObject()) {
            Map<String, Object> map = new LinkedHashMap<>();
            for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) {
                map.put(entry.getKey(), toJava(entry.getValue()));
            }
            return map;
        }
        if (element.isJsonArray()) {
            List<Object> list = new ArrayList<>();
            for (JsonElement item : (JsonArray) element) {
                list.add(toJava(item));
            }
            return list;
        }
        if (element.isJsonNull()) {
            return null;
        }
        JsonPrimitive primitive = element.getAsJsonPrimitive();
        if (primitive.isNumber()) {
            String number = primitive.getAsString();
            return number.contains(".") || number.contains("e") || number.contains("E") ? primitive.getAsDouble()
                    : (Object) primitive.getAsLong();
        }
        return primitive.isBoolean() ? primitive.getAsBoolean() : primitive.getAsString();
    }

    private static List<JsonObject> records(Collection<Event> events) {
        List<JsonObject> records = new ArrayList<>();
        for (Event e : events) {
            Object record = e.getField(GuardConstants.GUARDIUM_RECORD_FIELD_NAME);
            Assertions.assertNotNull(record, "event without Guardium record: " + e.getField("tags"));
            records.add(JsonParser.parseString(record.toString()).getAsJsonObject());
        }
        return records;
    }

    private static JsonObject sentence(JsonObject record) {
        return record.getAsJsonObject("data").getAsJsonObject("construct").getAsJsonArray("sentences").get(0)
                .getAsJsonObject();
    }

    private static String fields(JsonObject record) {
        return sentence(record).get("fields").toString();
    }

    private static void assertTime(LocalDateTime expected, JsonObject record) {
        long millis = record.getAsJsonObject("time").get("timstamp").getAsLong();
        long expectedMillis = expected.toInstant(ZoneOffset.UTC).toEpochMilli();
        Assertions.assertTrue(Math.abs(millis - expectedMillis) < 1000,
                "time " + millis + " expected about " + expectedMillis);
    }

    private static class TestMatchListener implements FilterMatchListener {

        private final AtomicInteger matchCount = new AtomicInteger(0);

        @Override
        public void filterMatched(Event event) {
            matchCount.incrementAndGet();
        }

        public int getMatchCount() {
            return matchCount.get();
        }
    }
}
