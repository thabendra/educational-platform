// PLT-11 AC-7: 100 requests per second to hello through ingress-nginx while hello is upgraded to a new digest.
// Run by deploy/ci/platform-smoke.sh: k6 run -e TARGET=http://<ingress> -e DURATION=180s k6.js
// Any failed request or failed check makes k6 exit non-zero (the thresholds).
import http from 'k6/http';
import { check } from 'k6';

export const options = {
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
  const res = http.get(`${__ENV.TARGET}/hello`, { timeout: '5s' });
  check(res, { 'status 200': (r) => r.status === 200 });
}
