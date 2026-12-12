/*
 * Copyright © 2025 Software GmbH, Darmstadt, Germany and/or its licensors
 *
 * SPDX-License-Identifier: Apache-2.0
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 *
 */

package com.softwareag.adabas.auditing.logstash;

import java.util.Collection;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.ibm.guardium.universalconnector.commons.GuardConstants;
import com.ibm.guardium.universalconnector.commons.structures.Record;

import co.elastic.logstash.api.Configuration;
import co.elastic.logstash.api.Context;
import co.elastic.logstash.api.Event;
import co.elastic.logstash.api.Filter;
import co.elastic.logstash.api.FilterMatchListener;
import co.elastic.logstash.api.LogstashPlugin;
import co.elastic.logstash.api.PluginConfigSpec;

/**
 * Logstash filter {@code adabas_guardium_filter}: maps the audit data of the Adabas Auditing Server
 * (AUD) to Guardium records.
 *
 * <p>
 * The input plug-in {@code adabas_auditing_input} parses the AUD messages and passes every audited
 * command as one event, with its sections in the field given by the setting {@code source} (default
 * {@code adabas-auditing}). The filter maps the command with {@link Parser#parseRecord(Map)}, removes
 * that field and sets the Guardium record as JSON in the field
 * {@value GuardConstants#GUARDIUM_RECORD_FIELD_NAME} and the name of the source field in {@code type}.
 *
 * <p>
 * Events of the input that are no audited command are passed on unchanged, with a tag: a status
 * element of the Event Replicator or a record that is no AUD record, like the data of a replicated file
 * ({@value Constants#LOGSTASH_TAG_SKIP_NOT_COMMAND}), an audit record
 * the input could not parse ({@value Constants#LOGSTASH_TAG_RECORD_NOT_PARSED}) and a message it could
 * not parse ({@value Constants#LOGSTASH_TAG_PARSE_ERROR}). An audited command the filter cannot map is
 * passed on unchanged with the tag {@value Constants#LOGSTASH_TAG_MAPPING_ERROR} and the error is
 * logged. Events without the source field are passed on unchanged.
 *
 * <p>
 * The filter keeps no state: the input passes the metadata (GFFT) of the file with every command, so
 * the pipeline can run with any number of workers.
 */
// class name must match plugin name
@LogstashPlugin(name = "adabas_guardium_filter")
public class AdabasGuardiumFilter implements Filter {

    private static final Logger logger = LogManager.getLogger(AdabasGuardiumFilter.class);

    /** Field of the event with the audited command from the input plug-in. */
    public static final PluginConfigSpec<String> SOURCE_CONFIG = PluginConfigSpec.stringSetting("source",
            "adabas-auditing");

    private final String id;
    private final String sourceField;
    private final Gson gson = new GsonBuilder().serializeNulls().create();

    /**
     * Creates the filter, as Logstash does for the plug-in.
     *
     * @param id      ID of the plug-in in the pipeline
     * @param config  configuration, with the setting {@code source}
     * @param context context of the plug-in, not used; Logstash needs this constructor
     */
    public AdabasGuardiumFilter(final String id, final Configuration config, final Context context) {
        this.id = id;
        this.sourceField = config.get(SOURCE_CONFIG);
        logger.debug("Adabas Auditing Filter created with id: {}, source field: {}", id, sourceField);
    }

    /**
     * Maps every event with an audited command to a Guardium record; other events are tagged or passed
     * on unchanged. The events are returned in their order; only the mapped events are reported to the
     * listener.
     */
    @Override
    @SuppressWarnings("unchecked")
    public Collection<Event> filter(final Collection<Event> events, final FilterMatchListener matchListener) {
        for (final Event e : events) {
            if (!(e.getField(sourceField) instanceof Map<?, ?> field)) {
                continue;
            }
            final Map<String, Object> audit = (Map<String, Object>) field;
            final String skipTag = skipTag(audit);
            if (skipTag != null) {
                e.tag(skipTag);
                continue;
            }
            final Record record;
            try {
                record = Parser.parseRecord(audit);
            } catch (RuntimeException ex) {
                logger.error("Audited command cannot be mapped: {}", Parser.printable(ex), ex);
                e.tag(Constants.LOGSTASH_TAG_MAPPING_ERROR);
                continue;
            }
            e.remove(sourceField);
            e.setField(GuardConstants.GUARDIUM_RECORD_FIELD_NAME, gson.toJson(record));
            e.setField("type", sourceField);
            matchListener.filterMatched(e);
        }
        return events;
    }

    /**
     * The tag for an event of the input that is no audited command: a message or an audit record the
     * input could not parse, a status element or a record that is no AUD record. {@code null} for an
     * audited command.
     */
    private static String skipTag(final Map<String, Object> audit) {
        if (audit.containsKey(Constants.PARSE_ERROR)) {
            return Constants.LOGSTASH_TAG_PARSE_ERROR;
        }
        if (audit.containsKey(Constants.NOT_PARSED)) {
            return Constants.LOGSTASH_TAG_RECORD_NOT_PARSED;
        }
        if (!Parser.isCommand(audit)) {
            return Constants.LOGSTASH_TAG_SKIP_NOT_COMMAND;
        }
        return null;
    }

    /** The settings of the filter: {@code source}. */
    @Override
    public Collection<PluginConfigSpec<?>> configSchema() {
        return List.of(SOURCE_CONFIG);
    }

    @Override
    public String getId() {
        return this.id;
    }
}
