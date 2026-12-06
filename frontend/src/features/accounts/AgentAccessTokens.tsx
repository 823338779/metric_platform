import { useEffect, useId, useState, type FormEvent } from 'react';
import { createHttpClient } from '../../api/httpClient';

type TokenMetadata = {
  id: string;
  name: string;
  expiresAt: string | null;
  revokedAt: string | null;
};
type Issued = { token: TokenMetadata; accessToken: string };

export function AgentAccessTokens({ accountId }: { accountId: string }) {
  const path = `/tenant/accounts/${encodeURIComponent(accountId)}/agent-tokens`;
  const formId = useId();
  const [tokens, setTokens] = useState<TokenMetadata[] | null>(null);
  const [name, setName] = useState('');
  const [expiry, setExpiry] = useState('');
  const [issued, setIssued] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  // 只在打开当前账号的令牌管理时读取列表。
  useEffect(() => {
    const request = new AbortController();
    createHttpClient()<TokenMetadata[]>(path, { signal: request.signal })
      .then(setTokens)
      .catch(() => {
        if (!request.signal.aborted) setError('无法读取令牌');
      });
    return () => request.abort();
  }, [path]);

  async function issue(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy || !name.trim()) return;
    setBusy(true);
    setError('');
    try {
      const result = await createHttpClient()<Issued>(path, {
        method: 'POST',
        body: JSON.stringify({
          name: name.trim(),
          expiresAt: expiry ? new Date(expiry).toISOString() : null,
        }),
      });
      setTokens((items) => [result.token, ...(items ?? [])]);
      setIssued(result.accessToken);
      setName('');
    } catch {
      setError('无法生成令牌，请检查名称和到期日期');
    } finally {
      setBusy(false);
    }
  }

  async function revoke(id: string) {
    setBusy(true);
    setError('');
    try {
      const request = createHttpClient();
      await request(`${path}/${encodeURIComponent(id)}`, { method: 'DELETE' });
      setTokens(await request<TokenMetadata[]>(path));
    } catch {
      setError('无法更新令牌状态');
    } finally {
      setBusy(false);
    }
  }

  return (
    <section aria-label="Agent 访问令牌">
      {error && <p role="alert">{error}</p>}
      <form className="account-form" onSubmit={issue}>
        <label htmlFor={`${formId}-name`}>令牌名称</label>
        <input
          id={`${formId}-name`}
          required
          maxLength={120}
          value={name}
          onChange={(e) => setName(e.target.value)}
        />
        <label htmlFor={`${formId}-expiry`}>到期时间（留空为永不过期）</label>
        <input
          id={`${formId}-expiry`}
          type="datetime-local"
          value={expiry}
          onChange={(e) => setExpiry(e.target.value)}
        />
        <button type="submit" disabled={busy || !!issued || tokens === null}>
          生成令牌
        </button>
      </form>
      {issued && (
        <div role="status">
          <p>请复制令牌并保存。关闭此提示后无法再次查看。</p>
          <code>{issued}</code>
          <button type="button" onClick={() => setIssued('')}>
            已保存
          </button>
        </div>
      )}
      {tokens?.length === 0 && <p>暂无令牌</p>}
      {tokens && tokens.length > 0 && (
        <ul>
          {tokens.map((token) => (
            <li key={token.id}>
              <strong>{token.name}</strong>{' '}
              {token.revokedAt
                ? '已撤销'
                : token.expiresAt
                  ? new Date(token.expiresAt).toLocaleString()
                  : '永不过期'}{' '}
              {!token.revokedAt && (
                <button type="button" disabled={busy} onClick={() => void revoke(token.id)}>
                  撤销
                </button>
              )}
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}
