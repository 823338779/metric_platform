import { cleanup, render, screen, fireEvent } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { TenantAccountsPage } from './TenantAccountsPage';
import { saveAuthSession, clearAuthSession } from '../../api/auth';

afterEach(() => {
  cleanup();
  clearAuthSession();
  vi.unstubAllGlobals();
});

it('creates a read-only account using the current manager session', async () => {
  saveAuthSession({
    accessToken: 'fixture',
    tokenType: 'Bearer',
    expiresIn: 3600,
    identity: {
      identityId: 'manager',
      subject: 'manager',
      displayName: '管理者',
      authVersion: 1,
      role: 'TENANT_MANAGER',
      tenant_id: 'tn_00001',
    },
  });
  let created = false;
  const fetcher = vi.fn(async (url: string, init: RequestInit) => {
    if (init.method === 'POST') {
      created = true;
      return Response.json({ identityId: 'new-reader' }, { status: 201 });
    }
    if (url.endsWith('/accounts')) {
      const accounts = [{ id: 'existing', username: 'existing' }];
      if (created) accounts.push({ id: 'new-reader', username: 'reader' });
      return Response.json(accounts);
    }
    return Response.json([]);
  });
  vi.stubGlobal('fetch', fetcher);
  render(<TenantAccountsPage />);
  fireEvent.click(screen.getByRole('button', { name: '新建账号' }));
  fireEvent.change(screen.getByLabelText('登录名'), { target: { value: 'reader' } });
  fireEvent.change(screen.getByLabelText('初始密码'), { target: { value: 'fixture-password' } });
  fireEvent.click(screen.getByRole('button', { name: '创建只读账号' }));
  expect(await screen.findByText('只读账号已创建')).toBeTruthy();
  expect(fetcher).toHaveBeenCalledWith(
    '/api/v1/tenant/accounts',
    expect.objectContaining({
      body: JSON.stringify({ username: 'reader', password: 'fixture-password' }),
    }),
  );
  expect(await screen.findByRole('heading', { name: 'reader' })).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: '新建账号' }));
  expect((screen.getByLabelText('初始密码') as HTMLInputElement).value).toBe('');
});

it('issues a token for the signed-in manager without selecting a reader', async () => {
  saveAuthSession({
    accessToken: 'fixture',
    tokenType: 'Bearer',
    expiresIn: 3600,
    identity: {
      identityId: 'manager-id',
      subject: 'admin',
      displayName: '管理者',
      authVersion: 1,
      role: 'TENANT_MANAGER',
      tenant_id: 'tn',
    },
  });
  const fetcher = vi.fn(async (_url: string, init: RequestInit) =>
    init.method === 'POST'
      ? Response.json({ token: { id: 'id', name: '我的 Agent' }, accessToken: 'mpat_fixture' })
      : Response.json([]),
  );
  vi.stubGlobal('fetch', fetcher);
  render(<TenantAccountsPage />);
  fireEvent.click(screen.getByRole('button', { name: '我的 Agent 访问令牌' }));
  await screen.findByText('暂无令牌');
  fireEvent.change(screen.getByLabelText('令牌名称'), { target: { value: '我的 Agent' } });
  fireEvent.click(screen.getByRole('button', { name: '生成令牌' }));
  expect(await screen.findByText('mpat_fixture')).toBeTruthy();
  expect(fetcher).toHaveBeenCalledWith(
    '/api/v1/tenant/accounts/manager-id/agent-tokens',
    expect.objectContaining({ method: 'POST' }),
  );
});

it.each([
  ['owner', '我的查询属性'],
  ['reader-id', '查询属性'],
])('编辑账号 %s 的门店属性并重新读取保留前导零的值', async (accountId, label) => {
  saveAuthSession({
    accessToken: 'fixture',
    tokenType: 'Bearer',
    expiresIn: 3600,
    identity: {
      identityId: 'owner',
      subject: 'owner',
      displayName: '管理者',
      authVersion: 1,
      role: 'TENANT_MANAGER',
      tenant_id: 'tn',
    },
  });
  let stored = { departmentIds: ['D'], storeIds: [] as string[] };
  const fetcher = vi.fn(async (url: string, init: RequestInit) => {
    if (url.endsWith('/accounts')) return Response.json([{ id: 'reader-id', username: '读者' }]);
    if (url.endsWith('/' + accountId + '/attributes')) {
      if (init.method === 'PUT') stored = JSON.parse(init.body as string);
      return Response.json(stored);
    }
    return Response.json([]);
  });
  vi.stubGlobal('fetch', fetcher);
  render(<TenantAccountsPage />);
  fireEvent.click(await screen.findByRole('button', { name: label }));
  fireEvent.change(await screen.findByLabelText('门店 ID（每行一个）'), {
    target: { value: '00101\n102' },
  });
  fireEvent.click(screen.getByRole('button', { name: '保存属性' }));
  await screen.findByText('属性已保存');
  expect(stored).toEqual({ departmentIds: ['D'], storeIds: ['00101', '102'] });
  fireEvent.click(screen.getByRole('button', { name: /关\s*闭/ }));
  fireEvent.click(screen.getByRole('button', { name: label }));
  expect(await screen.findByDisplayValue(/00101/)).toBeTruthy();
});
