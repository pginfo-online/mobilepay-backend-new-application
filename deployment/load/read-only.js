import http from 'k6/http'
import { check, sleep } from 'k6'

const origin = __ENV.BASE_URL || 'http://localhost:8080'
const token = __ENV.ACCESS_TOKEN

export const options = {
  stages: [
    { duration: '20s', target: 5 },
    { duration: '40s', target: 5 },
    { duration: '10s', target: 0 },
  ],
  thresholds: {
    http_req_failed: ['rate<0.01'],
    http_req_duration: ['p(95)<300'],
  },
}

if (!token) throw new Error('Set ACCESS_TOKEN to a test customer access token')

export default function () {
  const response = http.get(origin + '/api/v1/transactions?limit=20', {
    headers: { Authorization: 'Bearer ' + token },
  })
  check(response, { 'history returned': res => res.status === 200 })
  sleep(2)
}
