# EDB Postgres Advanced Server 17 (EDB AS 17)

> This procedure is validated on EDB Postgres Advanced Server 17 with the data directory `/var/lib/edb_audit` and port `5444`. Adjust the paths and port to match your installation.

* Tested versions: 17
* Environment: On-premises
* Supported inputs: Kafka Connect Syslog 2.0 (push)
* Supported Guardium versions:
    * Guardium Data Protection: Appliance bundle 12.2.5 or later

Kafka Connect is a framework for streaming data between Apache Kafka and other systems. This connector enables you to monitor PostgreSQL audit logs through syslog.

---

## Prerequisites

| Component | Required version |
|-----------|-----------------|
| EDB Postgres Advanced Server | 17 (17.11.0+) |
| rsyslog | 8.x |

---

## Configuring EDB Postgres Advanced Server 17

1. Connect as a superuser, enable the native audit engine in CSV format, and then reload the configuration:
   
   ```sql
   ALTER SYSTEM SET edb_audit = 'csv';
   ALTER SYSTEM SET edb_audit_destination = 'file';
   ALTER SYSTEM SET edb_audit_directory = '/var/lib/edb_audit';  -- default; must       match the imfile path in the rsyslog configuration
   ALTER SYSTEM SET edb_audit_statement = 'all';
   ALTER SYSTEM SET edb_audit_connect = 'all';
   ALTER SYSTEM SET edb_audit_disconnect = 'all';
   SELECT pg_reload_conf();
   ```

   **Important:** The `edb_audit` parameter accepts `none`, `csv`, `xml`, or `json` values, but not `all`. To audit all statement types, use `edb_audit_statement = 'all'`.

2. Ensure that rsyslog can read the audit directory:

   ```bash
   sudo chmod 755 /var/lib/edb_audit
   sudo chmod 644 /var/lib/edb_audit/*.csv
   ```

---

## Configuring rsyslog

1. If SELinux is enforcing on the database server, allow the syslog port that the rsyslog configuration uses as the target port, and then restart rsyslog. Otherwise, logs might not be forwarded:

   ```bash
   semanage port -a -t syslogd_port_t -p tcp <PORT>
   semanage port -l | grep syslogd_port_t  # <PORT> should now be listed
   systemctl restart rsyslog
   ```

2. Create or edit the `/etc/rsyslog.d/edb_audit.conf` file:

   ```conf
   module(load="imfile")
   
   template(name="UcFormat" type="string"
       string="%timegenerated:::date-rfc3339%,%HOSTNAME%,<DB_SERVER_IP>,<DB_SERVER_FQDN>,<DB_PORT>,serverHostname=<DB_SERVER_FQDN> serverPort=<DB_PORT> %msg%\n"
   )

   input(
       type="imfile"
       file="/var/lib/edb_audit/audit-*.csv"
       tag="edb-audit"
       ruleset="edb_to_uc"
       startmsg.regex="^[[:digit:]]{4}-[[:digit:]]{2}-[[:digit:]]{2}"
   )

   ruleset(name="edb_to_uc") {
       action(
           type="omfwd"
           template="UcFormat"
           protocol="tcp"
           target="<UC_KAFKA_BROKER_1>"
           port="<SYSLOG_PORT>"
           action.resumeRetryCount="-1"
           queue.type="LinkedList"
           queue.size="10000"
           queue.saveOnShutdown="on"
       )
   }
   ```

   | Placeholder | Example | Notes |
   |-------------|---------|-------|
   | `<DB_SERVER_IP>` | `0.0.0.0` | IP address of the EDB host |
   | `<DB_SERVER_FQDN>` | `edb-server.example.com` | Must match **Database hostname** in the universal connector user interface |
   | `<DB_PORT>` | `5444` | Port that EDB Postgres Advanced Server listens on |
   | `<UC_KAFKA_BROKER_N>` | `kafka-broker.example.com` | Kafka broker hostname |
   | `<SYSLOG_PORT>` | `5002` | Must match **Syslog port** in the universal connector user interface |

   **Important:** The `serverHostname=` and `serverPort=` tokens in the template are required. The parser uses them to identify the database server. Without them, Guardium shows the server as `0.0.0.0:-1`.

3. Restart rsyslog:

   ```bash
   sudo systemctl restart rsyslog
   ```

---

## Configuring the universal connector in Guardium

Click **Universal Connector > Add connector**, and then select **PostgreSQL On-Premise Over Syslog Connect 2.0**.

| Field | Value |
|-------|-------|
| **Syslog port** | Must match `port=` in the rsyslog `omfwd` action |
| **Syslog listener** | `TCP` or `TCPSSL` |
| **Database hostname** | Must match `serverHostname=` in the rsyslog template |

---

## Troubleshooting

#### ERROR: invalid value for parameter "edb_audit": "all"

If this error occurs, `edb_audit` is set to `all`. The `edb_audit` parameter sets the log format, not the audit scope. Use `edb_audit = 'csv'` and `edb_audit_statement = 'all'`.

#### No traffic in Guardium

If no traffic appears in Guardium, use one of the following solutions.

- If rsyslog shows "permission denied", the `/var/lib/edb_audit` directory is not readable by rsyslog. Run `chmod 755 /var/lib/edb_audit && chmod 644 /var/lib/edb_audit/*.csv`.

- If the ports do not match, align the `port=` value in the rsyslog configuration with the **Syslog port** value in the universal connector.

#### Server shows as 0.0.0.0:-1 in Guardium

If the server shows as `0.0.0.0:-1` in Guardium, the `serverHostname=` or `serverPort=` token might be missing from `UcFormat`. Add both tokens to the rsyslog template.

#### Audit CSV files are not created

If the audit CSV files are not created, `edb_audit_destination` might not be set to `file`. Set `edb_audit_destination = 'file'` and reload the configuration.

#### SELinux blocks the syslog port

If SELinux is enforcing and logs are still not forwarded, allow the syslog port and restart rsyslog:

```bash
semanage port -a -t syslogd_port_t -p tcp <PORT>
semanage port -l | grep syslogd_port_t  # <PORT> should now be listed
systemctl restart rsyslog
```