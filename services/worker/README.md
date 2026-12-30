# worker

## What the service does

The processing Worker. It takes `process.video` jobs from the SQS queue `sparta-jobs` one at a time and turns a
vendor's raw upload into streams that can be played: the thumbnail, the renditions and the manifests in
`sparta-media`, then a DONE or FAILED result for Video. It has no database, no Redis and no API of its own; its one
web server is the management port (health for the probes, metrics). FFmpeg is in its image.

## Its specs

- `sparta-spec/backend/05-worker/WRK-01-job-consumer.yml` (taking and keeping a job): this step is the service itself.
- `sparta-spec/backend/05-worker/WRK-02-probe-validate.yml` (probe): FFprobe reads the real file (`probe/`) and
  refuses one that can't be published: NOT_MP4, NO_VIDEO, NO_AUDIO, NOT_LANDSCAPE, RESOLUTION_NOT_ACCEPTED. FFprobe
  runs without the network (`-protocol_whitelist file`) and for 2 minutes at most.
- `sparta-spec/backend/05-worker/WRK-04-thumbnail.yml` (thumbnail): the vendor's JPG or PNG becomes the standard
  card JPG (`thumbnail/`): checked by its first bytes and its header size (≤ 10,000 px), made upright from its EXIF
  orientation, flattened on white, fitted within 1280 × 720, written without any metadata, to
  `sparta-media/thumbnails/{videoId}/1.jpg` (kept a year: the key is versioned). A missing upload is
  THUMBNAIL_MISSING; a file over Video's `video.upload.thumbnail-max-bytes` (2 MB) or not a usable image is
  THUMBNAIL_INVALID.
- `sparta-spec/backend/05-worker/WRK-05-parallel-segment-upload.yml` (upload): each finished rendition folder goes
  to `sparta-media/streams/{videoId}/<folder>/` in the background (`upload/`), with the S3 Transfer Manager on the
  CRT client: `worker.s3.parallel-puts` (32) PUTs at once, each file retried 3 times. Every file gets its
  Content-Type and `public, max-age=31536000, immutable`; a file of another kind fails the try. After every folder:
  meta.json, manifest.mpd, then master.m3u8 last, so the done marker means every file is there. The CRT client loads
  native code: the chart sets `JDK_JAVA_OPTIONS=--enable-native-access=ALL-UNNAMED` (the tests and bootRun too).
- `sparta-spec/backend/05-worker/WRK-06-results-retries-dlq.yml` (result): every job ends with one
  `processing.result` on `sparta-results` (`SqsResultReporter`): DONE from meta.json, REJECTED with its reason at
  once, FAILED INTERNAL when the 3rd try fails. An error before that lets the message go at once (a quiet retry,
  `worker_retries_total`). The done marker is checked first, on every receive: a job that sent DONE and died
  before the delete is DONE again, never FAILED. A result SQS doesn't accept keeps the message hidden: it comes
  back after the visibility timeout (900 s). The job runs in the span `process sparta-jobs`, in Video's trace.
- WRK-03 (encode): later; until then the Worker has no step pipeline (`JobSteps`) and only its tests run jobs. The
  deployed Worker starts all the same and runs idle: its poller is never started (`worker.idle` in the log), so
  `sparta-jobs` is not read and no job is taken and failed. With a `JobSteps` bean the poller starts by itself.

## How to run it locally

```bash
./gradlew :services:worker:bootRun
curl localhost:8081/actuator/health/readiness
```

Tests: `./gradlew :services:worker:check` (tests, coverage ≥ 70 %, locked versions). The probe's tests run the real
FFprobe of the Worker's image in a container without a network (`./gradlew :services:worker:test --tests '*Probe*'`;
the first run builds that image).

Image (with FFmpeg): `docker build -f deploy/docker/Dockerfile.service --build-arg SERVICE=worker --build-arg EXTRA_PACKAGES=ffmpeg --build-arg GIT_COMMIT=$(git rev-parse HEAD) -t sparta/worker:$(git rev-parse HEAD) .`

On kind: `helm dependency build services/worker/chart && helm upgrade --install worker services/worker/chart --set image.digest=<digest>`

Smoke tests (`smoke/smoke.sh`, run by `deploy/ci/service-smoke.sh` after the deploy on kind): the Worker has no API,
so they run on the management port (`svc/worker-management`, the script's `# smoke-port: management` line): live,
ready, `/actuator/info`, and nothing but health and info open there.

On Kubernetes (`chart/values.yaml`):
- one job per pod, on the worker nodes (`sparta-batch`); no CPU autoscaler. On AWS, KEDA runs 0 to 10 pods on the
  queue's length (`deploy/helm/sparta-service/examples/worker-aws.yaml`, PLT-11);
- `/tmp` holds the job's files (raw ≤ 4 GB plus the renditions): an emptyDir of `tmp.sizeLimit` 20Gi, with the
  same `ephemeral-storage` request so the pod lands on a node with room.

## Settings it reads

The shared `sparta.service.*` settings and the `worker.*` settings of `contracts/config/config-catalogue.yaml`
(read as `sparta.worker.*`), with their defaults there. A missing or wrong value stops the start, naming the setting.

| Setting | Environment variable | Default | Used for |
|---------|----------------------|---------|----------|
| worker.concurrency | SPARTA_WORKER_CONCURRENCY | 1 | jobs per pod; only 1 is allowed (more work means more pods) |
| worker.visibility-heartbeat-sec | SPARTA_WORKER_VISIBILITY_HEARTBEAT_SEC | 300 | how often a running job's message is hidden again |
| worker.max-attempts | SPARTA_WORKER_MAX_ATTEMPTS | 3 | receives before a job is reported FAILED without work |
| worker.s3.raw-bucket | SPARTA_WORKER_S3_RAW_BUCKET | sparta-raw | the uploads (`raw/{videoId}/source.mp4`) |
| worker.s3.media-bucket | SPARTA_WORKER_S3_MEDIA_BUCKET | sparta-media | the streams and the done marker (`streams/{videoId}/`) |
| worker.ladder.heights | SPARTA_WORKER_LADDER_HEIGHTS | 1080, 720, 480, 360, 240 | the heights a video may have (else RESOLUTION_NOT_ACCEPTED) |
| worker.thumbnail.width | SPARTA_WORKER_THUMBNAIL_WIDTH | 1280 | the card image fits within width × width·9/16 (1280 × 720) |
| worker.thumbnail.jpeg-quality | SPARTA_WORKER_THUMBNAIL_JPEG_QUALITY | 85 | the card image's JPG quality (1 to 100) |

On AWS the buckets are `sparta-raw-<account id>` and `sparta-media-<account id>` (PLT-10): the AWS deploy sets both
with `SPARTA_AWS_ACCOUNT_ID` (the queue URL of `sparta-jobs` is built from it and the region).

The other encode and upload settings (`worker.ladder.video-kbps`, `worker.encode.*`, ...) are read
by their own specs.

Secrets: none yet.

## Contracts it serves and calls

- Serves: nothing (no API).
- Consumes: `process.video` from `sparta-jobs` (`contracts/asyncapi/events.yaml`).
- Calls: S3 (reads `sparta-raw/raw/*`, reads and writes `sparta-media/streams/*`, writes
  `sparta-media/thumbnails/*`); sends `processing.result` to `sparta-results` (WRK-06).

## Owner

The media team.
