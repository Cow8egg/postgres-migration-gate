# Optional managed PostgreSQL checks

No hosted runs are implied. The default CI jobs get no cloud credentials or OIDC token. The opt-in probe requires a dedicated test instance and a trusted Linux runner with Python 3.10+ and psql 17. Provisioning, network access and teardown stay with the operator. Both services can incur charges.

## 1. Google Cloud SQL

1. Enable IAM database authentication on an isolated PostgreSQL instance. Register a dedicated service account as an IAM database user. Give it Cloud SQL Client and Cloud SQL Instance User on the narrowest applicable resource. It needs no project-wide editor or database administrator role.
2. In a separate protected deployment workflow, use [Workload Identity Federation](https://docs.cloud.google.com/iam/docs/workload-identity-federation-with-deployment-pipelines) with issuer `https://token.actions.githubusercontent.com` and the provider resource as audience. Map `google.subject=assertion.sub`, `attribute.repository_owner_id=assertion.repository_owner_id`, `attribute.repository_id=assertion.repository_id`, `attribute.environment=assertion.environment`, `attribute.ref=assertion.ref` and `attribute.event_name=assertion.event_name`. Apply this provider condition after substituting both numeric IDs.

   ```text
   assertion.repository_owner_id == 'OWNER_NUMBER' &&
   assertion.repository_id == 'REPOSITORY_NUMBER' &&
   assertion.environment == 'migration-review' &&
   assertion.ref == 'refs/heads/main' &&
   assertion.event_name == 'workflow_dispatch'
   ```

3. Use a dedicated pool. Bind `roles/iam.workloadIdentityUser` on this service account only to `principalSet://iam.googleapis.com/projects/PROJECT_NUMBER/locations/global/workloadIdentityPools/POOL/attribute.repository_id/REPOSITORY_NUMBER`. Require independent environment review and protected main. Limit `id-token: write` to that job. Confirm another repository, environment and branch cannot exchange a token before enabling the probe.
4. On the isolated runner obtain ADC through that federation using service account impersonation. Start a verified [Cloud SQL Auth Proxy v2](https://docs.cloud.google.com/sql/docs/postgres/iam-logins) with the same account. Only trusted processes may share the runner. The local hop is plaintext on loopback. The proxy authenticates the remote TLS connection. Use a private route and add `--private-ip` where required.

   ```sh
   cloud-sql-proxy --auto-iam-authn --address 127.0.0.1 --port 15432 "$INSTANCE_CONNECTION_NAME"
   ```

5. Complete the database setup below. In another process on that runner, use the service account email without the trailing `.gserviceaccount.com`.

   ```sh
   python3 lab/cloud.py google --user "$IAM_DATABASE_USER" --allow-disposable-ddl
   ```

## 2. Azure Database for PostgreSQL Flexible Server

Use an isolated Azure VM with a system-assigned managed identity. An Entra administrator must [map that identity to a PostgreSQL role](https://learn.microsoft.com/en-us/azure/postgresql/security/security-connect-with-managed-identity). Configure private routing and a current trusted CA bundle. Complete the same database setup. Run on the VM.

```sh
python3 lab/cloud.py azure --host "$SERVER.postgres.database.azure.com" \
  --user "$MANAGED_IDENTITY_ROLE" --ca "$TRUSTED_CA_BUNDLE" --allow-disposable-ddl
```

The client requests an access token from the VM metadata service for the Azure database audience. It uses a temporary mode-0600 libpq password file in a private directory and verifies the server certificate and hostname directly. The token is absent from process arguments, child environment values and reports. Use an ephemeral VM and encrypted or memory-backed temporary storage. A hard kill can interrupt file removal.

## Database setup and decision

For either provider, an administrator creates a dedicated database named `gate_disposable` and cluster roles `gate_v1` and `gate_v2` with NOLOGIN and no membership. Do not reuse existing roles. Grant the mapped login only CONNECT and CREATE on this database, with no superuser or CREATEROLE. Use one probe at a time.

The first psql invocation checks the database, login and elevated attributes. The second runs [the probe](../lab/cloud.py) in a transaction. It creates a new schema, applies the checked-in V1 and V2 SQL with the schema placeholder resolved, tests both write directions, checks column grants, rolls back and verifies schema removal. A mismatched login, missing grant, existing probe schema or timeout fails closed. Repeat with CREATE revoked to distinguish successful login from DDL permission. Never pass unreviewed migrations to this job.

A passing result covers connectivity and selected SQL privileges. It cannot certify provider session termination, network failover, full Flyway execution or deployment safety. Destroy the proxy, runner, disposable database and roles, remove IAM bindings and retire paid instances after the test. Cloud logs and audit trails can outlive SQL rollback.
