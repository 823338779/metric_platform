import { useEffect, useState } from 'react';
import { Alert, Button, Modal } from 'antd';
import { createAccountPolicyApi } from '../../api/authApi';

const LINE = '\n';
const DEPARTMENTS = '部门 ID（每行一个）';
const STORES = '门店 ID（每行一个）';
const splitIds = (text: string) => text.split(/\r?\n/).filter((value) => value.length > 0);

/** 管理者自身和读者复用同一表单；关闭后重新打开会重新取数。 */
export function AccountAttributesButton({
  accountId,
  label,
}: {
  accountId: string;
  label: string;
}) {
  const [open, setOpen] = useState(false);
  return (
    <>
      <Button onClick={() => setOpen(true)}>{label}</Button>
      {open && (
        <AccountAttributes key={accountId} accountId={accountId} close={() => setOpen(false)} />
      )}
    </>
  );
}

function AccountAttributes({ accountId, close }: { accountId: string; close: () => void }) {
  const [draft, setDraft] = useState<{ department: string; store: string }>();
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  const [saved, setSaved] = useState(false);
  useEffect(() => {
    let active = true;
    createAccountPolicyApi()
      .attributes(accountId)
      .then((values) => {
        if (active)
          setDraft({
            department: values.departmentIds.join(LINE),
            store: values.storeIds.join(LINE),
          });
      })
      .catch(() => {
        if (active) setError('账号属性读取失败，请重新打开。');
      });
    return () => {
      active = false;
    };
  }, [accountId]);

  // 两个属性集在一个请求内替换；读取失败时不会把现有值误清空。
  async function save() {
    if (!draft || saving) return;
    setError('');
    setSaved(false);
    setSaving(true);
    try {
      const values = await createAccountPolicyApi().replace(accountId, {
        departmentIds: splitIds(draft.department),
        storeIds: splitIds(draft.store),
      });
      setDraft({ department: values.departmentIds.join(LINE), store: values.storeIds.join(LINE) });
      setSaved(true);
    } catch (e) {
      setError(e instanceof Error ? e.message : '账号属性保存失败');
    } finally {
      setSaving(false);
    }
  }
  return (
    <Modal
      open
      title="账号查询属性"
      onCancel={close}
      closable={!saving}
      mask={{ closable: !saving }}
      keyboard={!saving}
      footer={
        <>
          <Button disabled={saving} onClick={close}>
            关闭
          </Button>
          <Button type="primary" loading={saving} disabled={!draft} onClick={save}>
            保存属性
          </Button>
        </>
      }
    >
      {error && <Alert type="error" title={error} />}
      {saved && <Alert type="success" title="属性已保存" />}
      {draft && (
        <div className="account-form">
          <label htmlFor="policy-departments">{DEPARTMENTS}</label>
          <textarea
            id="policy-departments"
            rows={3}
            disabled={saving}
            value={draft.department}
            onChange={(event) => {
              setSaved(false);
              setDraft({ ...draft, department: event.target.value });
            }}
          />
          <label htmlFor="policy-stores">{STORES}</label>
          <textarea
            id="policy-stores"
            rows={3}
            disabled={saving}
            value={draft.store}
            onChange={(event) => {
              setSaved(false);
              setDraft({ ...draft, store: event.target.value });
            }}
          />
        </div>
      )}
      {!draft && !error && <p>正在读取账号属性…</p>}
    </Modal>
  );
}
