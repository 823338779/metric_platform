import { useEffect, useState } from 'react';
import { Alert, Button, Modal, Space } from 'antd';
import { getAuthSession } from '../../api/auth';
import { createAccountPolicyApi, type PolicyAccount } from '../../api/authApi';
import { ApiProblem } from '../../api/httpClient';
import {
  createDatasetPolicyApi,
  type DatasetPolicy,
  type PolicyAttribute,
} from '../../api/buildCatalogApi';

type Target = { buildId: string; nodeId: string; columns?: Record<string, string> | null };
type Loaded = { assetId: string; accounts: PolicyAccount[]; policy: DatasetPolicy };
const DEPARTMENT = 'DEPARTMENT_IDS';
const STORE = 'STORE_IDS';
const ROW_TYPE = /^(?:(?:VAR)?CHAR(?:\([1-9]\d*\))?|STRING|(?:TINY|SMALL|BIG|LARGE)?INT|INTEGER)$/i;

/** 弹窗绑定到固定构建和节点，重新打开才重读当前策略。 */
export function DatasetPolicyButton(props: Target) {
  const [open, setOpen] = useState(false);
  return (
    <>
      <Button onClick={() => setOpen(true)}>查询权限</Button>
      {open && <DatasetPolicyEditor {...props} close={() => setOpen(false)} />}
    </>
  );
}

function DatasetPolicyEditor({ buildId, nodeId, columns, close }: Target & { close: () => void }) {
  const [data, setData] = useState<Loaded>();
  const [account, setAccount] = useState('');
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [busy, setBusy] = useState(false);
  const [stale, setStale] = useState(false);
  useEffect(() => {
    let active = true;
    const api = createDatasetPolicyApi();
    const identity = getAuthSession()?.identity;
    if (!identity) return;
    // 并行读取读者与固定资产；只有资产身份唯一时才读取完整策略。
    Promise.all([
      createAccountPolicyApi().readers(),
      api
        .dataset(buildId, nodeId)
        .then(async (assetId) => ({ assetId, policy: await api.get(assetId) })),
    ])
      .then(([readers, values]) => {
        if (!active) return;
        const accounts = [{ id: identity.identityId, username: identity.displayName }, ...readers];
        setAccount(identity.identityId);
        setData({ ...values, accounts });
      })
      .catch((e) => {
        if (active) setError(e instanceof Error ? e.message : '查询权限读取失败');
      });
    return () => {
      active = false;
    };
  }, [buildId, nodeId]);

  const available = !!columns && Object.keys(columns).length > 0;
  const hasRules =
    !!data && (data.policy.rowConditions.length > 0 || data.policy.columnDenials.length > 0);
  // 失效字段也保留在草稿中，管理员可显式清理，不静默删除旧规则。
  const fields = [
    ...new Set([
      ...Object.keys(columns ?? {}),
      ...(data?.policy.rowConditions.map((r) => r.columnName) ?? []),
      ...(data?.policy.columnDenials.map((d) => d.columnName) ?? []),
    ]),
  ];
  function update(policy: DatasetPolicy) {
    if (data) setData({ ...data, policy });
    setNotice('');
    setError('');
  }
  async function submit(clear: boolean) {
    if (!data || busy || stale || (!clear && !available)) return;
    setBusy(true);
    setNotice('');
    setError('');
    const api = createDatasetPolicyApi();
    try {
      let policy: DatasetPolicy;
      if (clear) {
        await api.clear(data.assetId);
        policy = await api.get(data.assetId);
      } else policy = await api.replace(data.assetId, buildId, data.policy);
      setData({ ...data, policy });
      setNotice(clear ? '策略已清空' : '策略已保存');
    } catch (e) {
      if (e instanceof ApiProblem && e.problem.status === 409) setStale(true);
      setError(e instanceof Error ? e.message : '查询策略写入失败');
    } finally {
      setBusy(false);
    }
  }
  return (
    <Modal
      open
      title="数据集查询权限"
      width={680}
      onCancel={close}
      closable={!busy}
      keyboard={!busy}
      mask={{ closable: !busy }}
      footer={
        <Space>
          <Button danger disabled={!hasRules || stale || busy} onClick={() => void submit(true)}>
            清空策略
          </Button>
          <Button disabled={busy} onClick={close}>
            关闭
          </Button>
          <Button
            type="primary"
            loading={busy}
            disabled={!data || !available || stale}
            onClick={() => void submit(false)}
          >
            保存策略
          </Button>
        </Space>
      }
    >
      {error && <Alert type="error" showIcon title={error} />}
      {notice && <Alert type="success" title={notice} />}
      {!data && !error && <p>正在读取查询权限…</p>}
      {data && (
        <>
          {!available && <Alert type="warning" title="该构建缺少物理字段清单，无法保存策略。" />}
          <label className="policy-account">
            限制账号
            <select value={account} disabled={busy} onChange={(e) => setAccount(e.target.value)}>
              {data.accounts.map((a) => (
                <option key={a.id} value={a.id}>
                  {a.username}
                </option>
              ))}
            </select>
          </label>
          <div className="policy-fields">
            <table>
              <thead>
                <tr>
                  <th>物理字段</th>
                  <th>所有账号的行条件</th>
                  <th>所选账号禁用</th>
                </tr>
              </thead>
              <tbody>
                {fields.map((name) => {
                  const attribute =
                    data.policy.rowConditions.find((r) => r.columnName === name)?.attribute ?? '';
                  const denied = data.policy.columnDenials.some(
                    (d) => d.columnName === name && d.accountId === account,
                  );
                  return (
                    <tr key={name}>
                      <th scope="row">
                        {name}
                        <small>{columns?.[name] ?? '字段已失效'}</small>
                      </th>
                      <td>
                        <select
                          aria-label={name + ' 行条件'}
                          value={attribute}
                          disabled={
                            busy ||
                            stale ||
                            !available ||
                            (!attribute && !ROW_TYPE.test(columns?.[name] ?? ''))
                          }
                          onChange={(e) => {
                            const other = data.policy.rowConditions.filter(
                              (r) => r.columnName !== name,
                            );
                            const next = e.target.value as PolicyAttribute;
                            update({
                              ...data.policy,
                              rowConditions: next
                                ? [...other, { columnName: name, attribute: next }]
                                : other,
                            });
                          }}
                        >
                          <option value="">无限制</option>
                          <option value={DEPARTMENT}>匹配账号部门</option>
                          <option value={STORE}>匹配账号门店</option>
                        </select>
                      </td>
                      <td>
                        <input
                          type="checkbox"
                          aria-label={'禁止访问 ' + name}
                          checked={denied}
                          disabled={busy || stale || !available || (!denied && !columns?.[name])}
                          onChange={() =>
                            update({
                              ...data.policy,
                              columnDenials: denied
                                ? data.policy.columnDenials.filter(
                                    (d) => d.columnName !== name || d.accountId !== account,
                                  )
                                : [
                                    ...data.policy.columnDenials,
                                    { columnName: name, accountId: account },
                                  ],
                            })
                          }
                        />
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        </>
      )}
    </Modal>
  );
}
