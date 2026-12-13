# Runtime OS test container maintenance

Tag disposable test containers when creating them. Use the same project and task identifiers for a whole test run. Set a unique batch, the full Git commit, and one of the supported purposes. Docker records creation and finish timestamps. Never reuse these labels for production or rollback containers.

```sh
docker run --rm \
  --label runtime-os.test.environment=test \
  --label runtime-os.test.project=runtime-os \
  --label "runtime-os.test.task=$task_id" \
  --label "runtime-os.test.batch=$batch_id" \
  --label "runtime-os.test.commit=$(git rev-parse HEAD)" \
  --label runtime-os.test.purpose=fixture \
  "$fixture_image"
```

For standalone synchronous fixtures, `--rm` releases the container when its process exits. The test runner should stop its owned containers on success, failure, cancellation and timeout. It can record immutable container IDs and use a termination handler for normal shutdown. After a runner or daemon crash, confirm the task is terminal in its execution ledger before stopping any surviving container by its recorded ID. Retain the test evidence before removing its origin. Keep stateful candidate stacks and rollback snapshots under their existing Compose and storage lifecycle.

Preview recovery for a specific task after the grace period, then apply the same filters.

```sh
python3 scripts/cleanup-runtime-test-containers.py --project runtime-os --task "$task_id"
python3 scripts/cleanup-runtime-test-containers.py --project runtime-os --task "$task_id" --apply
```

The default grace period is 60 minutes from container exit. The script inspects the current Docker context and selects only stopped containers with exact ownership labels, no mounts, and no port bindings. The supported purposes are `fixture`, `smoke`, `benchmark` and `ui-preview`. Removal uses a full immutable ID without forcing and without removing volumes. Unlabelled legacy resources require an ownership review. Images, volumes, networks and build caches have separate retention procedures because they can be shared by production and test workloads.

Keep task evidence and pending work on their development branches, run acceptance in an isolated environment, and integrate complete changes after acceptance. Verify the release and its rollback assets before reclaiming test resources.
