import http from 'k6/http';
import { check } from 'k6';

export const options = {
  stages: [
    { duration: '10s', target: 20 },
    { duration: '20s', target: 150 },
    { duration: '5s', target: 0 },
  ],
};

export default function () {
  if (Math.random() < 0.9) {
    const res = http.get('http://localhost:8080/6LAze', {
      redirects: 0,
      tags: { name: 'GET /{shortCode}' },
    });
    check(res, { 'redirect status is 302': (r) => r.status === 302 });
  } else {
    const payload = JSON.stringify({ longUrl: 'https://www.google.com/search?q=system+design' });
    const params = { headers: { 'Content-Type': 'application/json' } };
    const res = http.post('http://localhost:8080/api/v1/urls', payload, params);
    check(res, { 'create status is 201': (r) => r.status === 201 });
  }
}