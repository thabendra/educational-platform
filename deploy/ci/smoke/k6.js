// 100 requests per second while a service is upgraded to a new digest. Run by deploy/ci/platform-smoke.sh:
//   PLT-11 AC-7  hello, from a pod in the cluster:  TARGET=http://hello.sparta.svc.cluster.local:8080
//   GW-01 AC-10  the gateway, through ingress-nginx: TARGET=http://<ingress> REQUEST_PATH=/v1/nothing EXPECT_STATUS=404
//                (the gateway's own answer: no service behind it needed)
//   k6 run -e TARGET=... [-e REQUEST_PATH=/hello] [-e EXPECT_STATUS=200] [-e DURATION=180s] [-e NEW_CONNECTIONS=1] k6.js
// Any other status, a timeout or a dropped connection fails the request; one failure makes k6 exit non-zero.
// NEW_CONNECTIONS=1 (AC-7): a new connection per request. A Kubernetes Service chooses the pod per connection, so a
// kept-alive connection would stay on a pod being replaced; real callers choose per request (ingress-nginx, Linkerd).
import http from 'k6/http';
import { check } from 'k6';

const path = __ENV.REQUEST_PATH || '/hello';
const expected = parseInt(__ENV.EXPECT_STATUS || '200', 10);
http.setResponseCallback(http.expectedStatuses(expected));   // only this status counts as a success

export const options = {
  noConnectionReuse: __ENV.NEW_CONNECTIONS === '1',
  scenarios: {
    upgrade: {
      executor: 'constant-arrival-rate',
      rate: 100,
      timeUnit: '1s',
      duration: __ENV.DURATION || '180s',
      preAllocatedVUs: 50,
      maxVUs: 200,
    },
  },
  thresholds: {
    http_req_failed: ['rate==0'],
    checks: ['rate==1'],
  },
  summaryTrendStats: ['avg', 'p(95)', 'p(99)', 'max'],
};

export default function () {
  const res = http.get(`${__ENV.TARGET}${path}`, { timeout: '5s' });
  check(res, { [`status ${expected}`]: (r) => r.status === expected });
}
