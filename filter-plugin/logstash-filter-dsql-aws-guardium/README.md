# Amazon Aurora DSQL-Guardium Logstash filter

### Meet Aurora DSQL

- Environment: AWS
- Supported inputs: S3 (pull)
- Supported Guardium versions:
  - Guardium Data Protection: 11.4 and above

This filter reads [Amazon Aurora DSQL audit records](https://docs.aws.amazon.com/aurora-dsql/latest/userguide/audit-logging-records.html) and turns each one into a [Guardium record](https://github.com/IBM/universal-connectors/blob/main/common/src/main/java/com/ibm/guardium/universalconnector/commons/structures/Record.java). Guardium parses the SQL itself with its PostgreSQL parser (`PGRS`).

Aurora DSQL delivers audit records to an Amazon S3 bucket that you own, as gzip-compressed files with one JSON record on each line. The filter is a Logstash configuration only. It needs no plug-in other than the S3 input.

## 1. Enabling audit logging in Aurora DSQL

Follow [Getting started with audit logging](https://docs.aws.amazon.com/aurora-dsql/latest/userguide/audit-logging-setup.html):

1. Set up audit log delivery for the cluster to an S3 bucket.
2. Choose the classes of statements to audit, for example:

   ```sql
   ALTER SYSTEM SET dsql_audit.log = 'ddl, role, write';
   ```

3. Keep `dsql_audit.log_statement` on. Guardium needs the statement text to parse the SQL.

## 2. Configuring the filter in Guardium

1. Create IAM credentials, or a role to assume, that can call `s3:ListBucket` and `s3:GetObject` on the bucket. If the bucket uses SSE-KMS, also allow `kms:Decrypt` on its key. The cluster's customer managed key, if it has one, isn't needed: CloudWatch Logs decrypts `statement_text` and `parameters` before it delivers the records.
2. Copy [dsqlOverS3.conf](DsqlOverS3Package/dsqlOverS3.conf) and replace the values in angle brackets.
3. To limit the connector to one cluster's Region, keep the default `prefix`, `AWSLogs/<ACCOUNT_ID>/dsql/<REGION>/`. If you changed the object path of the delivery, use your path.
4. In Guardium, add the connector with the input and filter sections of the configuration.

The filter matches records on their `resource_arn`, not on the input's `type`, because each DSQL record has its own `type` field.

## 3. Field mapping

| Guardium record | Aurora DSQL audit record |
|---|---|
| `sessionId` | `session_id` |
| `dbName`, `accessor.serviceName` | `<account>:<cluster_id>:<database>`, with the account from `resource_arn` |
| `appUserName` | `iam_arn` |
| `time.timstamp` | `event_timestamp` |
| `accessor.dbUser` | `session_user` |
| `accessor.sourceProgram` | `client_application` |
| `accessor.serverHostName` | `<cluster_id>.dsql.<aws_region>.on.aws` |
| `accessor.serverType` | `Aurora DSQL` |
| `accessor.dbProtocol` | `POSTGRESQL` |
| `data.originalSqlCommand` | `statement_text` |
| `recordsAffected` | `rows_affected`, only when `dsql_audit.log_rows` is on |
| `sessionLocator` | `0.0.0.0` and `-1` for the client and server IP and port |

## 4. Limitations

- Audit records have no client IP address or port, so Guardium shows `0.0.0.0` as the client IP. Policies that depend on the client IP don't apply.
- Audit records don't include errors, so the filter sends no `SQL_ERROR` or `LOGIN_FAILED` exceptions.
- When `dsql_audit.log_statement` is off, `statement_text` is a placeholder and Guardium can't parse it.
- Bound parameter values (`parameters`) aren't sent to Guardium.
- One statement can produce more than one audit record, for example a `CREATE TABLE` with a primary key. Guardium shows each record.
