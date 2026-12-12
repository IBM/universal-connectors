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

/**
 * Constants of the filter: the tags of the events it does not map, the fixed values of the Guardium
 * record, the sections and keys of the audited command that the input plug-in
 * {@code adabas_auditing_input} passes, and the long names of the audit fields in the GFFT that the
 * Adabas Auditing Server (AUD) sends.
 *
 * <p>
 * The audit fields have lower case short names; the first letter gives the section: {@code a}
 * general, {@code b} request (former UABD ACBX), {@code c} client (former UABD CLNT), {@code d}
 * client LUW, {@code e} buffers (former UABD FBUF). Fields with upper case short names are the
 * fields of the audited file: the input passes them in the sections {@code data} and {@code before},
 * which the filter does not map, and their long names in {@code fileFields}.
 */
public final class Constants {
    private Constants() {}

    /**
     * Tag of an event without the section {@code general}, which is no audited command: a status
     * element of the Event Replicator or a record that is no AUD record, like the data of a replicated file.
     */
    public static final String LOGSTASH_TAG_SKIP_NOT_COMMAND = "_adabasguardium_skip_not_command";
    /** Tag of a Broker message the input could not parse (key {@value #PARSE_ERROR}). */
    public static final String LOGSTASH_TAG_PARSE_ERROR = "_adabasguardium_parse_error";
    /** Tag of an audit record the input could not parse (key {@value #NOT_PARSED}). */
    public static final String LOGSTASH_TAG_RECORD_NOT_PARSED = "_adabasguardium_record_not_parsed";
    /** Tag of an audited command the filter could not map to a Guardium record. */
    public static final String LOGSTASH_TAG_MAPPING_ERROR = "_adabasguardium_mapping_error";

    /** {@code dbProtocol} of the accessor. */
    public static final String DATA_PROTOCOL_STRING = "Adabas native audit";
    /** {@code serverType} of the accessor. */
    public static final String SERVER_TYPE_STRING = "Adabas";
    /** Value of a field of the Guardium record that is unknown. */
    public static final String UNKNOWN_STRING = "";
    /** Verb of the sentence of a command without command code and command type. */
    public static final String UNKNOWN_VERB = "UNKNOWN";
    /** Client and server IP of the session locator: the audit records have no IP addresses. */
    public static final String DEFAULT_IP = "0.0.0.0";

    // the audited command from the input plug-in: sections and keys
    /** Where the command comes from: sender, database, file, transaction (see {@code SOURCE_*}). */
    public static final String SECTION_SOURCE = "source";
    public static final String SECTION_GENERAL = "general";
    public static final String SECTION_REQUEST = "request";
    public static final String SECTION_CLIENT = "client";
    public static final String SECTION_CLIENT_LUW = "clientLuw";
    public static final String SECTION_BUFFERS = "buffers";
    /** Long name of every field of the audited file by its short name, from the GFFT. */
    public static final String SECTION_FILE_FIELDS = "fileFields";
    /** Sender name in the message header (AUD), the service name of the accessor. */
    public static final String SOURCE_SENDER = "sender";
    /** Adabas database ID, the database name of the record. */
    public static final String SOURCE_DATABASE_ID = "databaseId";
    /** File name from the GFFT, the object of the sentence. */
    public static final String SOURCE_FILE_NAME = "fileName";
    /** Commit time of the transaction (ISO time, UTC), if the command has no TIMESTAMP. */
    public static final String SOURCE_COMMIT_TIME = "commitTime";
    /** Error of a message the input could not parse. */
    public static final String PARSE_ERROR = "parseError";
    /** Reason why the input could not parse an audit record, for example without GFFT. */
    public static final String NOT_PARSED = "notParsed";

    // section a: general
    public static final String GENERAL_COMMAND_TYPE = "COMMAND-TYPE";
    public static final String GENERAL_TIMESTAMP = "TIMESTAMP"; // former UABHTIME, ISO time (UTC)

    // section b: request (former PAYLOAD_ACBX)
    public static final String RECORD_SESSION_ID = "CMDID";
    public static final String ACBX_CMD_CODE = "CMDCODE";
    public static final String ACBX_RSP_CODE = "RSPCODE";
    public static final String ACBX_RSP_SUB_CODE = "RSPSUBCODE";
    public static final String ACBX_ISN = "ISN";
    public static final String ACBX_DBID = "DBID";

    // section c: client (former PAYLOAD_CLNT)
    public static final String RECORD_APP_USER_NAME = "TPUSERID";
    public static final String ACCESSOR_DB_USER = "NATUID";
    public static final String ACCESSOR_SECURITY_USER = "SECUID";
    public static final String ACCESSOR_SERVER_HOST_NAME = "LPARNAME";
    public static final String ACCESSOR_SOURCE_PROGRAM = "NATPROG";

    // section d: client LUW
    public static final String LUW_USER_ID = "USERID";
    public static final String LUW_PROGRAM_NAME = "PROGRAM-NAME";
    public static final String LUW_MACHINE_NAME = "MACHINE-NAME";
    public static final String LUW_HOST_NAME = "HOST-NAME";
    public static final String LUW_OPERATING_SYSTEM_NAME = "OPERATING-SYSTEM-NAME";

    // section e: buffers (former PAYLOAD_FBUF)
    public static final String BUFFER_FORMAT_BUFFER = "FORMATBUFFER";

    /** Exception type of a command with a response code other than 0. */
    public static final String SQL_ERROR = "SQL_ERROR";

}
