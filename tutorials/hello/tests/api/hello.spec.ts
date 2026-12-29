import { expect, test } from '../fixtures';

test('says hello by name', async ({ request }) => {
  const response = await request.get('/api/hello/Ada');
  expect(response.status()).toBe(200);
  expect(await response.json()).toEqual({ message: 'Hello, Ada' });
});
