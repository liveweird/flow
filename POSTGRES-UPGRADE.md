# Upgrade Flow from PostgreSQL 18 to 19

The official image refuses to start PostgreSQL 19 against an existing PostgreSQL 18 volume.
This procedure stops writes, dumps the Flow database to a backup outside the volume, restores
into a separate directory on the same volume, then promotes the restored cluster. The original
`/var/lib/postgresql/18/docker` directory remains available for rollback.

These commands cover the stock Flow deployments with one `flow` database, owned by the configured
`POSTGRES_USER`. Confirm the source and destination use the same role and connection credentials.
Additional databases, custom roles and grants, tablespaces, extensions, or server configuration
need a separate preservation plan. Ensure the volume can hold both clusters and the backup
location can hold the compressed dump. Allow downtime for the whole operation.

Run the relevant procedure in Bash. Start with PostgreSQL 18 running and the new repository
checkout available. If an earlier deployment attempt stopped the old database, restart it using
the previous configuration before taking the backup. Stop on any failed command. Keep the
backup and the old cluster through validation.

Both procedures use these definitions. Add checks for data important to your installation before
taking the dump. The queries below compare Flyway history, installed extensions and row counts
across several Flow schemas.

```bash
set -euo pipefail
umask 077
backup_dir="$(mktemp -d "$HOME/flow-pg18-backup.XXXXXXXX")"
stage_data=/var/lib/postgresql/19/upgrade
check_sql="
  SELECT 'flyway', count(*), md5(string_agg(f::text, E'\\n' ORDER BY installed_rank))
    FROM flyway_schema_history f
  UNION ALL SELECT 'users', count(*), '' FROM users
  UNION ALL SELECT 'teams', count(*), '' FROM teams
  UNION ALL SELECT 'work_items', count(*), '' FROM norm.work_items
  UNION ALL SELECT 'extensions', count(*), string_agg(extname, ',' ORDER BY extname) FROM pg_extension
  ORDER BY 1
"
# PGDATA points to the pinned image's normal PostgreSQL 19 directory.
promote='
  test "$PGDATA" = /var/lib/postgresql/19/docker
  test "$(cat "$1/PG_VERSION")" = 19
  LC_ALL=C pg_controldata "$1" | grep -Eq "^Database cluster state: +shut down$"
  if [ -e "$PGDATA" ]; then rmdir "$PGDATA"; fi
  mv -T "$1" "$PGDATA"
'
```

The source checks require PostgreSQL 18 and `standard_conforming_strings=on`, the PostgreSQL
default. For a database that uses PostgreSQL 18's nonstandard string handling, use PostgreSQL 19
dump tools as described in the [PostgreSQL upgrade guide](https://www.postgresql.org/docs/19/upgrading.html).

## Docker Compose

Use the same Compose project and files you use to run Flow. Stop any other process that writes to
the database, including a host-run development server.

```bash
docker compose stop app
docker inspect --format '{{.Config.Image}}' "$(docker compose ps -q postgres)" > "$backup_dir/source-image.txt"
source_sql() {
  docker compose exec -T postgres sh -ec '
    exec psql -X -v ON_ERROR_STOP=1 -At -U "$POSTGRES_USER" -d "$POSTGRES_DB" "$@"
  ' sh "$@"
}
test "$(source_sql -c 'SHOW server_version_num')" -ge 180000
test "$(source_sql -c 'SHOW server_version_num')" -lt 190000
test "$(source_sql -c 'SHOW standard_conforming_strings')" = on
docker compose exec -T postgres test ! -e "$stage_data"
source_sql -c "$check_sql" > "$backup_dir/source.txt"
docker compose exec -T postgres sh -ec '
  exec pg_dump -Fc -U "$POSTGRES_USER" -d "$POSTGRES_DB"
' > "$backup_dir/flow.dump"
docker compose stop -t 120 postgres
```

Start the PostgreSQL 19 container with a private Unix socket and the staging directory. The
explicit `POSTGRES_DB=postgres` leaves the Flow database name available for `pg_restore --create`.

```bash
stage="flow-pg19-$(basename "$backup_dir")"
docker compose run --no-deps --detach --name "$stage" \
  -e "PGDATA=$stage_data" -e POSTGRES_DB=postgres postgres postgres -c listen_addresses=
stage_ready() {
  docker exec "$stage" sh -ec '
    test "$(cat /proc/1/comm)" = postgres
    pg_isready -U "$POSTGRES_USER" -d postgres
  '
}
for attempt in {1..60}; do
  if stage_ready; then break; fi
  sleep 2
done
stage_ready
docker exec -i "$stage" pg_restore --list < "$backup_dir/flow.dump" > "$backup_dir/archive.txt"
docker exec -i "$stage" sh -ec '
  exec pg_restore -U "$POSTGRES_USER" -d postgres --create --exit-on-error
' < "$backup_dir/flow.dump"
docker exec "$stage" sh -ec 'exec vacuumdb -U "$POSTGRES_USER" --analyze-in-stages -d flow'
docker exec "$stage" sh -ec '
  exec psql -X -v ON_ERROR_STOP=1 -At -U "$POSTGRES_USER" -d flow "$@"
' sh -c "$check_sql" > "$backup_dir/target.txt"
diff -u "$backup_dir/source.txt" "$backup_dir/target.txt"
docker stop -t 120 "$stage"
docker rm "$stage"
docker compose run --no-deps --rm --entrypoint sh postgres -ec "$promote" sh "$stage_data"
docker compose up -d --wait --no-deps postgres
test "$(source_sql -c 'SHOW server_version_num')" -ge 190000
source_sql -c "$check_sql" | diff -u "$backup_dir/source.txt" -
docker compose up -d --wait app
curl -fsS http://localhost:8084/api/v1/ready
```

Verify sign-in and the expected data in Flow after startup.

## Kubernetes

Use the namespace and context of the intended Flow deployment. The commands require `jq` and
assume the stock manifest names in the `flow` namespace. Pause any deployment automation that
would rescale the services. Record the current web and worker replica counts, stop any external
writers, then quiesce the Flow workloads.

```bash
k() { kubectl -n flow "$@"; }
app_replicas="$(k get deployment app -o jsonpath='{.spec.replicas}')"
worker_replicas="$(k get deployment worker -o jsonpath='{.spec.replicas}')"
writers="$(k get pods -l 'io.kompose.service in (app,worker)' -o name)"
k scale deployment app worker --replicas=0
while IFS= read -r pod; do
  if [ -n "$pod" ]; then k wait --for=delete "$pod" --timeout=180s; fi
done <<< "$writers"
test -z "$(k get pods -l 'io.kompose.service in (app,worker)' -o name)"
source_pod="$(k get pods -l io.kompose.service=postgres -o name)"
k get deployment postgres -o jsonpath='{.spec.template.spec.containers[0].image}' > "$backup_dir/source-image.txt"
source_sql() {
  k exec "$source_pod" -c flow-postgres -- sh -ec '
    exec psql -X -v ON_ERROR_STOP=1 -At -U "$POSTGRES_USER" -d "$POSTGRES_DB" "$@"
  ' sh "$@"
}
test "$(source_sql -c 'SHOW server_version_num')" -ge 180000
test "$(source_sql -c 'SHOW server_version_num')" -lt 190000
test "$(source_sql -c 'SHOW standard_conforming_strings')" = on
k exec "$source_pod" -c flow-postgres -- test ! -e "$stage_data"
source_sql -c "$check_sql" > "$backup_dir/source.txt"
k exec "$source_pod" -c flow-postgres -- sh -ec '
  exec pg_dump -Fc -U "$POSTGRES_USER" -d "$POSTGRES_DB"
' > "$backup_dir/flow.dump"
k scale deployment postgres --replicas=0
k wait --for=delete "$source_pod" --timeout=180s
```

Derive a temporary Pod from the new PostgreSQL Deployment, reusing its pinned image, Secret,
security context and claim. The Pod has no Service selector labels and PostgreSQL listens on a
local socket. The helper stays up after PostgreSQL stops so it can rename the directory offline.

```bash
stage=flow-postgres-19-upgrade
k create --dry-run=client -f k8s/postgres-deployment.yaml -o json |
  jq --arg name "$stage" --arg data "$stage_data" '
    {
      apiVersion: "v1", kind: "Pod", metadata: {name: $name},
      spec: (.spec.template.spec | .restartPolicy = "Never" |
        .containers[0] as $db |
        .containers[0] |= (
          del(.ports, .livenessProbe) |
          (.env[] | select(.name == "POSTGRES_DB").value) = "postgres" |
          .env += [{name: "PGDATA", value: $data}] |
          .args = ["postgres", "-c", "listen_addresses="] |
          .readinessProbe.exec.command = ["sh", "-ec",
            "test \"$(cat /proc/1/comm)\" = postgres && pg_isready -U \"$POSTGRES_USER\" -d postgres"]
        ) |
        .containers += [{name: "promote", image: $db.image,
          command: ["sleep", "infinity"], securityContext: $db.securityContext,
          resources: {requests: {cpu: "10m", memory: "16Mi"}, limits: {memory: "64Mi"}},
          volumeMounts: $db.volumeMounts}]
      )
    }
  ' | k create -f -
k wait --for=condition=Ready "pod/$stage" --timeout=180s
k exec -i "$stage" -c flow-postgres -- pg_restore --list < "$backup_dir/flow.dump" > "$backup_dir/archive.txt"
k exec -i "$stage" -c flow-postgres -- sh -ec '
  exec pg_restore -U "$POSTGRES_USER" -d postgres --create --exit-on-error
' < "$backup_dir/flow.dump"
k exec "$stage" -c flow-postgres -- sh -ec 'exec vacuumdb -U "$POSTGRES_USER" --analyze-in-stages -d flow'
k exec "$stage" -c flow-postgres -- sh -ec '
  exec psql -X -v ON_ERROR_STOP=1 -At -U "$POSTGRES_USER" -d flow "$@"
' sh -c "$check_sql" > "$backup_dir/target.txt"
diff -u "$backup_dir/source.txt" "$backup_dir/target.txt"
k exec "$stage" -c flow-postgres -- sh -ec 'kill -INT 1'
k wait --for='jsonpath={.status.containerStatuses[?(@.name=="flow-postgres")].state.terminated.exitCode}=0' \
  "pod/$stage" --timeout=180s
k exec "$stage" -c promote -- sh -ec "$promote" sh "$stage_data"
k delete pod "$stage" --wait=true
k apply -f k8s/postgres-deployment.yaml
k rollout status deployment/postgres --timeout=180s
source_pod="$(k get pods -l io.kompose.service=postgres -o name)"
test "$(source_sql -c 'SHOW server_version_num')" -ge 190000
source_sql -c "$check_sql" | diff -u "$backup_dir/source.txt" -
k scale deployment app --replicas="$app_replicas"
k scale deployment worker --replicas="$worker_replicas"
```

Check rollout status for the workloads you restarted. Verify application readiness, sign-in and
the expected data before resuming deployment automation.

## Rollback

Until writers restart, the old cluster contains the same Flow data as the promoted cluster. If
validation fails, stop any staging server and stop the regular PostgreSQL service before starting
the previous PostgreSQL 18 deployment with the same volume or claim and the image recorded in
`source-image.txt`. Restore the Flow workloads after verifying the old database. If staging failed,
inspect the stopped staging directory before moving it aside for a retry. Promotion only removes
a destination directory if it is empty.

Once writers have used PostgreSQL 19, the old cluster and logical backup represent the cutover
snapshot. Freeze writes and reconcile post-upgrade changes before switching back. Keep the
backup in protected storage according to your retention policy.
