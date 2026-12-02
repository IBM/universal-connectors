# Trusting custom CA certificates in UC 1.0

If your network uses a proxy that inspects SSL/TLS traffic, the proxy re-signs the connections with its own certificate authority (CA). The Universal Connector (UC 1.0) does not trust this CA by default, so connections from the connector to cloud endpoints can fail with certificate errors, such as `certificate verify failed`.

To fix this, add the CA certificate of your proxy to the Universal Connector. The connector then trusts it in addition to the standard public CAs.

## Before you begin

- You need root (or equivalent) access to the Guardium system where the Universal Connector runs.
- Get the CA certificate in PEM format. A PEM file is a text file that contains a `-----BEGIN CERTIFICATE-----` line. If your certificate is in a different format, convert it to PEM first. If the proxy uses intermediate CAs, include them as well.

## Procedure

1. Put the PEM file in the following directory on the Guardium system:

   ```
   /var/IBM/Guardium/uc/third_party/
   ```

   - The file name must end with a lowercase `.pem`, for example `my-proxy-ca.pem`.
   - A file can contain more than one certificate.
   - You can add more than one `.pem` file.

   Switch the managed unit (MU) to legacy mode (UC 1.0), and then upload the PEM file. Guardium copies it to the directory automatically.

   1. Make sure that the MU is in legacy mode.
   1. Open **Setup** > **Tools and Views** > **Configure Universal Connector**.
   1. In the **Upload and install plugins** section, click **Upload File**.
   1. Select the PEM file and click **Upload/install**.

2. Recreate the Universal Connector container so that it picks up the certificates. Run the following API on the Guardium system:

   ```
   grdapi run_universal_connector overwrite_old_instance="true"
   ```

   The certificates are loaded only when the container is created. Disabling and then enabling the Universal Connector, or running the API without `overwrite_old_instance`, starts the existing container again and does not load new, changed, or removed certificates. If no container exists yet, for example the first time that you enable the Universal Connector, a plain `grdapi run_universal_connector` is enough.

   **Attention:** `overwrite_old_instance` erases the saved data of the existing container and then restarts the Universal Connector. For details, see [Configuring the Guardium universal connector](/docs/Guardium%20Data%20Protection/uc_config_gdp.md).

3. Verify that the certificate was loaded. When the container is created, one line is written for each certificate file that was added:

   ```
   [build_third_party_ca_bundle] added my-proxy-ca.pem
   ```

   The Universal Connector writes this output to the following log file:

   ```
   /var/IBM/Guardium/uc/log/uc_handler.log
   ```

4. Check that the connection that failed before now works.

## Switching an MU to legacy mode

Legacy mode (UC 1.0) is controlled by the Guardium parameter `LEGACY_UC_CONFIG_ENABLED`. To turn it on, run the following command on the MU:

```
grdapi modify_guard_param paramName=LEGACY_UC_CONFIG_ENABLED paramValue=1
```

To turn it off, set `paramValue=0`.

- You can change this parameter only on a collector. On any other machine type, Guardium rejects the change with this message: `'LEGACY_UC_CONFIG_ENABLED' can be updated only on a collector machine.`
- You cannot turn on legacy mode while datasource profiles are deployed on the MU. Guardium rejects the change with this message: `Cannot enable legacy support as the datasource profiles are deployed on this collector.`
- You cannot turn off legacy mode while connector configurations (`.conf` files) exist on the MU. Guardium rejects the change with this message: `Cannot disable legacy support as datasource is configured on this collector.`

Switching modes changes how connectors are configured on the MU.

## Removing a certificate

Delete the `.pem` file from `/var/IBM/Guardium/uc/third_party/` and recreate the container as described in step 2 of the procedure. When no custom certificate files remain, the Universal Connector behaves as it did before.

## Important notes

- **Container re-creation is required.** The certificates are loaded only when the container is created. A new, changed, or deleted file has no effect until you complete step 2.
- **Certificates only.** Use only the public CA certificate. A file that contains a private key anywhere in it is skipped entirely, so never put a private key in this directory.
- **Invalid files are skipped.** A file is skipped if it is empty, contains a private key, has no `-----BEGIN CERTIFICATE-----` line, or cannot be parsed as certificates. This message is written for each skipped file:

  ```
  [build_third_party_ca_bundle] skipping <file>: not a certificate-only PEM
  ```

  The Universal Connector still starts. Correct the file and complete step 2 again.
- **The `.pem` extension is required.** Files with other extensions, such as `.crt`, `.cer`, or `.PEM`, are ignored. Rename the file if it is already in PEM format. If it is not, convert it to PEM first.
- **Every `.pem` file is trusted.** All certificate-only `.pem` files in the directory are added to the trust list. Keep only the certificates that you want the Universal Connector to trust in this directory.
- **Do not edit `ca-bundle-merged.pem`.** The Universal Connector generates this file in the same directory every time it creates the container, and it replaces any manual changes. To change the trusted certificates, edit your original `.pem` files.
- **Cleanup removes the certificates.** Running the Universal Connector cleanup (`uc_cleanup`, or `grdapi universal_connector_cleanup`) deletes the contents of the `third_party` directory. Add the certificate files again before you enable the Universal Connector.
- **Expired certificates.** Replace the file when the proxy CA certificate is renewed, and complete step 2.
- **Components with their own truststore.** Components that use their own Java truststore, including the Java-based plug-ins in [Which plug-ins are covered](#which-plug-ins-are-covered), are not affected by this procedure. See the documentation of the plug-in for how it handles custom CA certificates.
- **Startup failure.** If the Universal Connector does not start, search the log for one of the following messages:

  ```
  [build_third_party_ca_bundle] ERROR: failed to read the system CA bundle from the UC image
  [run_uc_container] ERROR: Failed to build the CA bundle
  ```

  Verify that the Universal Connector image is installed on the system, and then try again. If the problem continues, contact IBM Support.
