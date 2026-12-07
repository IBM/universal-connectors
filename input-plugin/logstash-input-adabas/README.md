# Adabas Auditing Logstash input plug-in

This is a Java plug-in for [Logstash](https://github.com/elastic/logstash).

It receives the audit data of the Adabas Auditing Server (AUD) from an EntireX Broker service. AUD sends the
audit data in the URB format of the Event Replicator. The input parses the messages with the Software AG library
`replication-binary-parser` and passes every audited command as one event, with its fields in the event field
`adabas-auditing` (see [Event](#event)). The filter plug-in `adabas_guardium_filter` creates the Guardium records
from these events.

## Requirements

The plug-in and its dependency `replication-binary-parser` are compiled for **Java 21** (class file version 65).
The filter plug-in `adabas_guardium_filter`, which runs in the same Logstash, is compiled for Java 21, too.

| Component                          | Minimum version                                    |
|------------------------------------|----------------------------------------------------|
| JDK used for the build             | Java 21                                            |
| JVM that runs Logstash             | Java 21                                            |
| Logstash                           | 9.x (bundles JDK 21)                               |
| Guardium Data Protection           | 12.2.3, or 12.x with patch 5008 (Logstash 9.3.3)   |
| `replication-binary-parser`        | 3.1.0                                              |

`replication-binary-parser` must be **3.1.0 or later**. Older versions fail the whole Broker message when the
payload of one record cannot be parsed, so the other audited commands of the message are lost, and they add
the part read of a message that cannot be parsed to the next message.

The plug-ins do **not** run on Logstash 8.x or on Guardium Data Protection versions before 12.2.3 without
patch 5008: those run Logstash on an older JVM, and loading the plug-ins fails with `UnsupportedClassVersionError`.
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

3. Clone this repository
4. Copy the Software AG library **replication-binary-parser-<version>.jar** (parser of the URB format of the
   Event Replicator, version **3.1.0 or later**, see [Requirements](#requirements)) to the directory **libs/**
   of this project. Keep only one version of it in **libs/**. This library is **not** part of this repository:
   it must be provided by Software AG (Software GmbH). Do not commit it: it is ignored by Git.
   The build checks it (task `checkReplicationParser`, before the compilation): it fails if the library is
   missing, if there is more than one, or if its version (`Implementation-Version` of its manifest, otherwise
   the file name) is older than 3.1.0.

   The build takes every `*.jar` file in **libs/** as a dependency. The other Software AG libraries are in
   **libs/** already:

   | Library                    | Content                                                     |
   |----------------------------|-------------------------------------------------------------|
   | `entirex-<version>.jar`    | EntireX Broker ACI for Java: receives the messages of AUD   |
   | `buffer-parser-2.1.0.jar`  | Adabas field formats, needed by `replication-binary-parser` |
   | `eap-sdk-<version>.jar`    | `DataObject`, in which the audited commands are mapped      |

   The other dependencies of `replication-binary-parser` (slf4j 2, Jackson, Apache Commons Lang) are taken from
   Maven Central.
5. Set the property variable **LOGSTASH_CORE_PATH**. This could be done in gradle.properties file
6. Assemble plug-in with the command `./gradlew assemble gem`

After that successful build a file **logstash-input-adabas_auditing_input-<version>-java.gem** is created in the root directory of the project.

See also [How to write a Java input plugin](https://www.elastic.co/guide/en/logstash/current/java-input-plugin.html).

## Tests

`assemble gem` does not run the unit tests. Run them with `./gradlew test` (it needs `replication-binary-parser`
in **libs/** as well); the coverage report of JaCoCo is written to `build/reports/jacoco/test/html/index.html`.

The tests use AUD messages captured from a Broker (`src/test/resources/samples`) and captured streams
(`src/test/resources/streams`, written with `captureFile`): every stream in that directory is replayed message by
message and must be parsed without error, so a new capture can be added there as a test. The connection to Broker
is replaced by a scripted connection (`FakeConnection`), so that reconnects, backouts and the capture file are
tested without a Broker.

## Install Plug-in

To install the plug-in use the command

```
logstash-plugin install --no-verify --local <full-path>/logstash-input-adabas_auditing_input-<version>-java.gem
```

## Run Logstash

Execute the command `logstash -f <file>` where `<file>`is your Logstash configuration file. An example is below.

## Plug-in Configuration Example

This configuration reads the data from the Adabas Auditing Server and writes the events to `stdout`. On
Guardium, the filter `adabas_guardium_filter` and the Guardium output follow instead (see
[IMPLEMENTATION_GUIDE.md](IMPLEMENTATION_GUIDE.md)).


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
output {
  stdout {
    codec => rubydebug
  }
}
```

## Plug-in Parameter

| Parameter     | Description                 | Type   | Default Value    |
| ------------- | --------------------------- | ------ | ---------------- |
| host          | Broker host name or IP address | String | "localhost"   |
| port          | Broker port, 1 to 65535     | Number | 3000             |
| brokerClass   | Class of the Broker service to which AUD sends the audit data | String | "class" |
| brokerServer  | Server of the Broker service | String | "server"        |
| brokerService | Service name of the Broker service | String | "service" |
| user          | User ID for the logon to Broker; required | String | none (required) |
| token         | Token of the user; a password setting, so that Logstash does not show it either (not written to the log). Best taken from the keystore, e.g. `token => "${BROKER_TOKEN}"` | Password | "" (none) |
| retryInterval | Seconds between two attempts to reach Broker, and pause after a receive error or a message that is given back to Broker, at least 1 | Number | 5 |
| retryCount    | After `retryCount + 1` receive errors in a row the input connects again; every `retryCount + 1`-th failed connection attempt in a row is logged as an error, the others as warnings. The input never gives up | Number | 10 |
| waitTime      | Seconds a receive waits for a message before it is repeated, at least 1 | Number | 30 |
| receiveLength | Receive buffer length in bytes; Broker adjusts it to a longer message | Number | 32767 |
| compression   | Not used; must be from 0 to 9, accepted for existing configurations | Number | 0 |
| restURL       | Not used any more, accepted for existing configurations (a warning is logged if set) | String | "" |
| captureFile   | File to which every Broker message is appended unchanged (length of 4 bytes, big endian, then the message), to replay the stream in tests; empty for none. The messages hold the audit data with the values of the fields, so a new file (and a directory created for it) can be read by its owner only. A symbolic link and a file that is no capture file are not written: the capture stays off, with an error in the log. An existing capture file keeps its permissions, with a warning if others can read it. For tests, not for production | String | "" |
| metadataPath  | Directory in which the GFFTs sent by AUD are stored (`metadata_*.json`), so that they are known after a restart; empty keeps them in memory only | String | "" |

The numeric parameters may also be given as strings, so that they can be taken from environment variables or
the keystore, e.g. `port => "${BROKER_PORT}"`. A value that is no number or outside its range stops the
pipeline at its start with an error.

Since version 2.0.0, `waitTime` and `retryInterval` must be at least 1 (seconds). A configuration with 0 or a
negative value, accepted by earlier versions, must be changed before the upgrade. `user` is required since
version 2.0.0, there is no default user any more; `token` has no default either (formerly `"token"`).

## Event

The input parses every Broker message and passes one event per audited command, as the input passed the
`DataObject` of every command of the former UABI format. The event field `adabas-auditing` holds the sections of
the command:

| Section      | Content                                                                                     |
| ------------ | ------------------------------------------------------------------------------------------- |
| `source`     | Where the command comes from: `sender`, `messageSequenceNumber`, `messageTime`, `subscription`, `transactionSequenceNumber`, `commitTime`, `databaseId`, `nucleusId`, `fileNumber`, `fileName`, `globalFormatId` |
| `general`    | Fields of the auditing server with short names `a..`, e.g. `SUB-TYPE`, `COMMAND-TYPE`, `TIMESTAMP` (ISO time, UTC) |
| `request`    | Short names `b..` (former ACBX), e.g. `CMDCODE`, `CMDID`, `RSPCODE`, `RSPSUBCODE`, `ISN`, `DBID`, `FNR` |
| `client`     | Short names `c..` (former CLNT), e.g. `NATUID`, `SECUID`, `NATPROG`, `TPUSERID`, `JOBID`     |
| `clientLuw`  | Short names `d..`, e.g. `USERID`, `HOST-NAME`, `PROGRAM-NAME`, `OPERATING-SYSTEM-NAME`       |
| `buffers`    | Short names `e..` (former FBUF), e.g. `FORMATBUFFER`, `SEARCHBUFFER`, `VALUEBUFFER`          |
| `other`      | Fields of the auditing server with other short names                                        |
| `data`       | Fields of the audited file, data image                                                      |
| `before`     | Fields of the audited file, before image                                                    |
| `fileFields` | Long name of every field of the audited file by its short name, from the GFFT               |

AUD writes one audited command as a base record (`SUB-TYPE` 0) and, for each part that is not in the base record,
a record with the data (1), the before image (2) or the buffers (3). The input joins these records into one event.
`DA-STATUS`, `BI-STATUS` and `FB-STATUS` `I` in the base record say which of these records follow. If AUD sends
some of them in the next Broker message, which continues the transaction, the event is passed on with that
message, complete; if the next message does not continue the transaction, or the input stops, it is passed on
as it is.
The field names are the long names of the GFFT (the short name where there is none). Blank fields are left out;
multiple-value and periodic group fields are lists; binary values that are no number are hex text, dates and
times ISO text, SQL null values `null`.

Other events in `adabas-auditing`:

| Content                    | Meaning                                                              |
| -------------------------- | -------------------------------------------------------------------- |
| `source`, `status`         | Status element of the Event Replicator                               |
| `source`, `notParsed`      | Record whose payload cannot be parsed, with the reason, e.g. because its GFFT is unknown or the payload does not match it. The other records of the message are passed as usual |
| `source`, `data`/`before`  | Record of another source than AUD (no audit fields)                  |
| `parseError`, `message`    | Broker message whose URB elements cannot be read (e.g. cut off), with the error and the message, Base64 encoded |

The events hold the values of the fields of the audited records (`data`, `before`; for `parseError` the whole
message), which may be personal data. The filter `adabas_guardium_filter` removes them from the commands it maps,
but passes the other events on unchanged; see "Sensitive Data in Tagged Events" in its README.

For an audited command without data and before image AUD writes the fields of the file in a layout that does
not follow the GFFT. The input parses such a record with the fields of the auditing server only, so that the
command is not lost.

AUD sends the GFFT (file metadata) of a file in the message stream, in front of its audit records, so the former
metadata REST server and the environment variable `REST_PATH` are not needed any more. As the input receives the
messages in the order AUD sent them, it knows the GFFT of every record; any number of pipeline workers can run the
filter. The unit of work is committed at the Broker after the events of the message have been passed to Logstash.
If that fails, the unit of work is backed out and Broker sends it again.

Broker delivers each message **at least once**, so an audit record can be passed on twice. When the input
stops, it passes on a command that it keeps back for the next message (see above), because no message follows
that could complete it. If the unit of work of that command's message is not committed at Broker yet (for example,
because the commit failed or Logstash stopped while the message was processed), Broker sends the message again
after the restart and the command is passed on a second time. The input then logs the warning
`Input stops with a unit of work of ... messages not committed at Broker`. Such a duplicate has the same
values, e.g. `TIMESTAMP`, as the first event, so it can be recognized in Guardium.

The input keeps the state of the parser in memory only, and a message that continues a transaction can only be
parsed after the message in which the transaction begins. So the audited commands of a message cannot be parsed,
and the message is passed as one `parseError` event, if AUD spreads a transaction over several Broker messages and

- Logstash restarts after a message of the transaction was committed, or
- the messages of the transaction committed so far exceed 64 MiB and the unit of work is backed out (the input logs
  the warning `Transaction continued over more than ... bytes of messages`).

The commands do not reach Guardium then; the `parseError` event holds the whole message, Base64 encoded.
