# Fujitsu PostgreSQL 17

> This procedure is validated on Fujitsu PostgreSQL 17 with the data directory
`/home/fepuser/fj17/data` and port `27500`. Adjust the paths and port to match your installation.

* Tested versions: 17
* Environment: On-premises
* Supported inputs: Kafka Connect Syslog 2.0 (push)
* Supported Guardium versions:
    * Guardium Data Protection: Appliance bundle 12.2.5 or later

Kafka Connect is a framework for streaming data between Apache Kafka and other systems. This connector enables you to monitor PostgreSQL audit logs through syslog.

---
## Prerequisites

| Component | Required version |
|-----------|----------------|
| **Fujitsu PostgreSQL** | **17** |
| pgaudit extension | 1.6 |
| rsyslog | 8.x |

---

## Configuring PostgreSQL

1. Edit the `postgresql.conf` file to enable csvlog output and pgaudit:

      ```conf
      log_destination = 'csvlog'
      logging_collector = on
      log_filename = 'postgresql-%Y-%m-%d_%H%M%S'   # no .csv extension
      log_directory = 'log'

      shared_preload_libraries = 'pgaudit'
      pgaudit.log = 'ddl, write, role'
      pgaudit.log_level = log
      ```

   **Important:** Do not include `.csv` in `log_filename`. PostgreSQL appends the extension automatically, which produces files with a double extension (*.csv.csv).

2. Reload the configuration:

      ```sql
      SELECT pg_reload_conf();
      ```

---

## Configuring rsyslog

1. If SELinux is enforcing on the database server, allow the syslog port (the target port that is used in the rsyslog configuration) and restart rsyslog. Otherwise, logs might not be forwarded.

      ```bash
      semanage port -a -t syslogd_port_t -p tcp <PORT>
      semanage port -l | grep syslogd_port_t  # <PORT> should now be listed
      systemctl restart rsyslog
      ```

2. Create or edit the `/etc/rsyslog.d/postgres-kafka.conf` file:

      ```conf
      module(load="imfile")

      template(name="UcFormat" type="string"
          string="%timegenerated:::date-rfc3339%,%HOSTNAME%,<DB_SERVER_IP>,<DB_SERVER_FQDN>,<DB_PORT>,serverHostname=<DB_SERVER_FQDN> serverPort=<DB_PORT> %msg%\n"
      )

      input(
          type="imfile"
          file="/home/fepuser/fj17/data/log/postgresql-*.csv"
          tag="postgres-audit"
          ruleset="pg_to_uc"
          startmsg.regex="^[[:digit:]]{4}-[[:digit:]]{2}-[[:digit:]]{2}"
      )

      ruleset(name="pg_to_uc") {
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
      | `<DB_SERVER_IP>` | `0.0.0.0` | IP address of the PostgreSQL host |
      | `<DB_SERVER_FQDN>` | `fujitsu17.example.com` | Must match `Database hostname` in the UC user interface |
      | `<DB_PORT>` | `27500` | Port that PostgreSQL listens on |
      | `<UC_KAFKA_BROKER_N>` | `guardium.example.com` | Kafka broker hostname |
      | `<SYSLOG_PORT>` | `5002` | Must match **Syslog port** in the UC user interface |

      **Important:** The `serverHostname=` and `serverPort=` tokens in the template are required. The parser uses them to identify the database server. Without them, Guardium shows the server as `0.0.0.0:-1`.

3. Restart rsyslog:

      ```bash
      sudo systemctl restart rsyslog
      ```

---
## Configuring the universal connector in Guardium

Click **Universal Connector > Add connector**, and then select
**PostgreSQL On-Premise Over Syslog Connect 2.0**.

| Field | Value |
|-------|-------|
| **Syslog port** | Must match `port=` in the rsyslog `omfwd` action |
| **Syslog listener** | `TCP` or `TCPSSL` |
| **Database hostname** | Must match `serverHostname=` in the rsyslog template |

--- 

## Troubleshooting

#### No traffic in Guardium

If no traffic appears in Guardium, use one of the following solutions.

- If the imfile path is wrong, point the `file` setting in the rsyslog configuration to `data/log/postgresql-*.csv`.

- If the ports do not match, align the `port=` value in the rsyslog configuration with the **Syslog port** value in the universal connector.


#### Server shows as 0.0.0.0:-1

If the server shows as `0.0.0.0:-1`, the `serverHostname=` and `serverPort=` tokens might be missing from the template. Add both tokens to `UcFormat`.


#### Log files have a double extension

If log files have a double extension (`*.csv.csv`), `log_filename` might contain `.csv`. Remove `.csv` from `log_filename`.


#### SELinux blocks the syslog port

If SELinux is enforcing and logs are still not forwarded, allow the syslog port and restart rsyslog:

```bash
semanage port -a -t syslogd_port_t -p tcp <PORT>
semanage port -l | grep syslogd_port_t  # <PORT> should now be listed
systemctl restart rsyslog
```

---