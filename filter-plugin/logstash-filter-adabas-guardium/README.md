# Adabas Auditing Guardium Logstash filter plug-in

This is a Java plug-in for [Logstash](https://github.com/elastic/logstash).

It maps the audit data of the Adabas Auditing Server (AUD) to Guardium records. The input plug-in
`adabas_auditing_input` receives the AUD messages from an EntireX Broker service, parses them and passes every
audited command as one event; this filter creates the Guardium record of every such event. See also the
[Implementation Guide](IMPLEMENTATION_GUIDE.md).

## Requirements

The plug-in is compiled for **Java 21** (class file version 65), like the input plug-in `adabas_auditing_input`,
which runs in the same Logstash.

| Component                          | Minimum version                                    |
|------------------------------------|----------------------------------------------------|
| JDK used for the build             | Java 21                                            |
| JVM that runs Logstash             | Java 21                                            |
| Logstash                           | 9.x (bundles JDK 21)                               |
| Guardium Data Protection           | 12.2.3, or 12.x with patch 5008 (Logstash 9.3.3)   |

The plug-in does **not** run on Logstash 8.x or on Guardium Data Protection versions before 12.2.3 without
patch 5008: those run Logstash on an older JVM, and loading the plug-in fails with `UnsupportedClassVersionError`.
If Logstash is started with a JVM other than its bundled JDK (`LS_JAVA_HOME`), that JVM must be Java 21 or later.
Check it with `<LS_JAVA_HOME>/bin/java -version`.

## Build

The build of this plug-in requires the access to an installation of Logstash.

1. Download Logstash from https://www.elastic.co/downloads/logstash
2. Copy the files **rubyUtils.gradle** and **versions.yml** from Github repository https://github.com/elastic/logstash to directory where you installed Logstash

   **Note:** We've identified issues with the `rubyUtils.gradle` file from the Logstash GitHub repository that may cause build failures for this project. Please make the following modifications to the `rubyUtils.gradle` file:

   - Issue 1: JRuby Version Resolution

     **Problem:** Dynamic version reference fails during build

     ```gradle
     // Original (causes build failure)
     classpath "org.jruby:jruby-core:${gradle.ext.versions.jruby.version}"
     ```

     **Solution:** Use the actual version number of jruby from versions.yml, for example:

     ```gradle
     // Fixed version
     classpath "org.jruby:jruby-core:9.4.13.0"
     ```

   - Issue 2: YAML Parsing

     **Problem:** Missing YAML parsing logic causes version resolution to fail

     **Solution:** Add the following YAML parsing code after the Ruby variables section:

     ```gradle
     // Ruby variables
     def versionsPath = project.hasProperty("LOGSTASH_CORE_PATH") ? LOGSTASH_CORE_PATH + "/../versions.yml" : "${projectDir}/versions.yml"

     // ⚠️Add this YAML parsing code below:
     // Read and parse versions.yml without external dependencies
     def versionsFile = new File(versionsPath)
     if (!versionsFile.exists()) {
         throw new GradleException("versions.yml file not found at: ${versionsPath}")
     }

     // Simple YAML parsing for versions.yml structure
     def versionsData = [:]
     def currentSection = null
     versionsFile.eachLine { line ->
         def trimmed = line.trim()
         if (trimmed && !trimmed.startsWith('#')) {
             if (!trimmed.startsWith(' ') && trimmed.endsWith(':')) {
                 // Top level section
                 currentSection = trimmed.replaceAll(':', '')
                 versionsData[currentSection] = [:]
             } else if (trimmed.startsWith('version:') || trimmed.startsWith('sha256:')) {
                 // Property in current section
                 def parts = trimmed.split(':', 2)
                 if (parts.length == 2 && currentSection) {
                     versionsData[currentSection][parts[0].trim()] = parts[1].trim()
                 }
             }
         }
     }

     // Set gradle.ext.versions
     gradle.ext.versions = versionsData
     versionMap = gradle.ext.versions
     ```

3. Clone the [guardium-universalconnector-commons project](https://github.com/IBM/guardium-universalconnector-commons) from GitHub to get helper classes for creating a Guardium record.
4. Build the Guardium jars following the instructions of the README.md. (Java 11 was required to build the jars)
5. Clone this repository
6. Set the property variable **LOGSTASH_CORE_PATH**. This could be done in gradle.properties file
7. Set the property variable **GUARDIUM_UNIVERSALCONNECTOR_COMMONS_PATH** to the directory of jars from step 4. This could be done in gradle.properties file
8. Assemble plug-in with the command `./gradlew assemble gem`

After that successful build a file **logstash-filter-adabas_guardium_filter-<version>-java.gem** is created in the root directory of the project.

See also [Developing new plug-ins for Guardium Data Protection](https://github.com/IBM/universal-connectors/blob/main/docs/Guardium%20Data%20Protection/developing_plugins_gdp.md).

## Tests

`assemble gem` does not run the unit tests. Run them with `./gradlew test`; the coverage report of JaCoCo is written
to `build/reports/jacoco/test/html/index.html` (XML in `build/reports/jacoco/test/jacocoTestReport.xml`).

- `ParserTest` tests the mapping of an audited command to the Guardium record, mostly as parameterized tests: every field from its section, the fallbacks, time zones, format buffers and
  response codes.
- `AdabasGuardiumFilterTest` runs the filter on the events of the input plug-in for captured AUD messages
  (`src/test/resources/events`), and on events that are tagged or passed on unchanged.

## Install Plug-in

To install the plug-in use the command

```
logstash-plugin install --no-verify --local <full-path>/logstash-filter-adabas_guardium_filter-<version>-java.gem
```

## Run Logstash

Execute the command `logstash -f <file>` where `<file>`is your Logstash configuration file. An example is below.

## Plug-in Configuration Example

This configuration reads the audit data from the Adabas Auditing Server with the input plug-in
`adabas_auditing_input`, maps it to Guardium records and writes the events to `stdout`.

```
input {
  adabas_auditing_input {
    brokerClass => "class"
    brokerServer => "server"
    brokerService => "service"
    host => "host"
    port => 3000
    token => "token"
    user => "user"
  }
}
filter {
  adabas_guardium_filter {
  }
}
output {
  stdout {
    codec => rubydebug
  }
}
```

The parameters of the input plug-in are described in the README of the input plug-in
(`input-plugin/logstash-input-adabas`).

## Filter Parameter

The input plug-in `adabas_auditing_input` parses the messages of the Adabas Auditing Server (AUD) and passes
every audited command as one event, with its sections (`source`, `general`, `request`, `client`, `clientLuw`,
`buffers`, `data`, `before`, `fileFields`) in the field given by `source`; see the README of the input plug-in.
The filter removes that field and sets the Guardium record as JSON in the field `GuardRecord` and the name of
the source field in `type`.

| Parameter     | Description                                                     | Type   | Default Value     |
| ------------- | --------------------------------------------------------------- | ------ | ----------------- |
| source        | Field with the audited command from the input plug-in           | String | "adabas-auditing" |

Events of the input that are no audited command are passed on unchanged, with a tag:

| Tag                                | Event                                                    |
| ---------------------------------- | -------------------------------------------------------- |
| `_adabasguardium_skip_not_command` | Status element of the Event Replicator, or a record that is no AUD record (e.g. data of a replicated file) |
| `_adabasguardium_record_not_parsed`| Audit record the input could not parse (e.g. no GFFT)    |
| `_adabasguardium_parse_error`      | Broker message the input could not parse                 |

An audited command the filter cannot map to a Guardium record is passed on unchanged with the tag
`_adabasguardium_mapping_error`; the error is in the Logstash log. Events without the field given by `source` are passed
on unchanged.

### Sensitive Data in Tagged Events

The events that the filter passes on unchanged hold the audit data as the input passed it, including the values
of the fields of the audited records, which may be personal data (names, addresses, dates of birth):

- `_adabasguardium_skip_not_command`: the record of a replicated file with all its field values (`data`, `before`);
- `_adabasguardium_record_not_parsed` and `_adabasguardium_mapping_error`: the whole command, with its data and
  before image;
- `_adabasguardium_parse_error`: the whole Broker message, Base64 encoded.

Only a mapped command loses these values: the filter removes the field given by `source`, and the Guardium record
has the names of the fields the command accessed, not their values. Every other output of the pipeline (`stdout`,
`file`, Elasticsearch, ...) gets the tagged events unchanged. Drop them where they are not needed, e.g.
`if [tags] { drop { } }` after the filter, or write them only where their access is restricted as for the audited
database, and delete them when they have been analyzed. The configuration example above writes every event to
`stdout`, for tests only.

The filter keeps no state, so the pipeline can run with any number of workers.

## Mapping to the Guardium Record

The fields of an audited command are named `<section>.<long name>`, as the input plug-in passes them. Where a
row lists several fields, the first one with a value is taken. A field without value is empty in the record; of a
field with several values (MU or PE field, passed as a list), the first value that is not empty is taken. A number
that is missing, no number or no whole number (like `1.5`) is 0, whether it is passed as number or as text.

| Guardium record            | Audited command                                                                      |
| -------------------------- | ------------------------------------------------------------------------------------ |
| `dbName`                   | `source.databaseId`, `request.DBID` (empty if both are 0)                            |
| `sessionId`                | `request.CMDID`                                                                      |
| `appUserName`              | `client.TPUSERID`                                                                    |
| `time`                     | `general.TIMESTAMP`, `source.commitTime` (ISO time; UTC without zone, else in its zone or offset; the current time if neither is valid) |
| `accessor.dbUser`          | `client.NATUID`, `client.SECUID`, `clientLuw.USERID`                                 |
| `accessor.osUser`          | `clientLuw.USERID`                                                                   |
| `accessor.serverHostName`  | `client.LPARNAME`                                                                    |
| `accessor.sourceProgram`   | `client.NATPROG`, `clientLuw.PROGRAM-NAME`                                           |
| `accessor.clientHostName`  | `clientLuw.HOST-NAME`, `clientLuw.MACHINE-NAME`                                      |
| `accessor.clientOs`        | `clientLuw.OPERATING-SYSTEM-NAME`                                                    |
| `accessor.serviceName`     | `source.sender`                                                                      |
| `accessor.dbProtocol`      | `Adabas native audit`                                                                |
| `accessor.serverType`      | `Adabas`                                                                             |
| `accessor.language`, `accessor.dataType` | `FREE_TEXT`, `CONSTRUCT`: Guardium does not parse the command           |
| sentence `verb`            | `request.CMDCODE`, `general.COMMAND-TYPE`, else `UNKNOWN`                            |
| sentence object (`FILE`)   | `source.fileName`                                                                    |
| sentence `fields`          | Fields of `buffers.FORMATBUFFER`, with their long names from `fileFields`            |
| `exception`                | Only if `request.RSPCODE` is not 0, see below                                        |

The fields of the format buffer are listed in their order and once each; lengths, formats, literals and edit
masks are left out. The format buffer ends at its first period outside of a literal (a period between two
digits, as in the length `7.2`, does not end it); what follows it is not read. Of a field range like `AA-AC` only the first and the last field are listed, as the order of
the fields of the file is not passed on. The values of the fields (`data`, `before`) are not mapped.

A command with a response code other than 0 has an exception of type `SQL_ERROR` with the description
`Response Code <RSPCODE>(<RSPSUBCODE>) received.` and the verb of the sentence (the command code, else the
command type, else `UNKNOWN`), with the ISN if there is one, as SQL string, e.g. `L1 with ISN 1`.

Example of a record (fields without value left out):

```json
{
  "sessionId": "01000101",
  "dbName": "17010",
  "appUserName": "TPUSER",
  "time": { "timstamp": 1794479258523, "minOffsetFromGMT": 0, "minDst": 0 },
  "accessor": {
    "dbUser": "NATUSER",
    "serverHostName": "LPAR1",
    "sourceProgram": "NATPROG1",
    "clientHostName": "host1",
    "clientOs": "Linux",
    "osUser": "luwuser",
    "serviceName": "AUDIT",
    "dbProtocol": "Adabas native audit",
    "serverType": "Adabas",
    "language": "FREE_TEXT",
    "dataType": "CONSTRUCT"
  },
  "data": {
    "construct": {
      "sentences": [
        {
          "verb": "L3",
          "objects": [ { "name": "EMPL", "type": "FILE" } ],
          "fields": [ "PERSONNEL-ID", "NAME" ]
        }
      ]
    }
  }
}
```
