import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { AgentAccessTokens } from './AgentAccessTokens';

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

it('shows the issued plaintext once and keeps only metadata in the list', async () => {
  const token = { id: 'token-id', name: '开发 Agent', expiresAt: null, revokedAt: null };
  const fetcher = vi.fn(async (_url: string, options: RequestInit) =>
    options.method === 'POST'
      ? Response.json({ token, accessToken: 'mpat_fixture' }, { status: 201 })
      : Response.json([]),
  );
  vi.stubGlobal('fetch', fetcher);
  render(<AgentAccessTokens accountId="reader" />);
  await screen.findByText('暂无令牌');
  fireEvent.change(screen.getByLabelText('令牌名称'), { target: { value: token.name } });
  fireEvent.click(screen.getByRole('button', { name: '生成令牌' }));
  expect(await screen.findByText('mpat_fixture')).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: '已保存' }));
  expect(screen.queryByText('mpat_fixture')).toBeNull();
  expect(screen.getByText(token.name)).toBeTruthy();
  expect(fetcher).toHaveBeenCalledWith(
    '/api/v1/tenant/accounts/reader/agent-tokens',
    expect.objectContaining({
      body: JSON.stringify({ name: token.name, expiresAt: null }),
    }),
  );
});
