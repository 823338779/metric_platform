import { getAccessToken, type AuthIdentity, type AuthSession } from './auth';
import { ApiProblem, createHttpClient, type Fetcher } from './httpClient';
import type { ProblemDetails } from './types';

const baseUrl = '/api/v1';

async function readProblem(response: Response): Promise<ApiProblem> {
  let problem: ProblemDetails = {
    title: 'Request failed',
    status: response.status,
    detail: `Request failed (${response.status})`,
  };

  try {
    problem = { ...problem, ...((await response.json()) as ProblemDetails) };
  } catch {
    // Use the sanitized fallback.
  }

  return new ApiProblem(problem);
}

export function createAuthApi(fetcher: Fetcher = fetch) {
  return {
    async login(username: string, password: string): Promise<AuthSession> {
      const response = await fetcher(`${baseUrl}/auth/token`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ username, password }),
      });
      if (!response.ok) throw await readProblem(response);
      return response.json() as Promise<AuthSession>;
    },

    async me(): Promise<AuthIdentity> {
      const response = await fetcher(`${baseUrl}/auth/me`, {
        headers: { Authorization: `Bearer ${getAccessToken() ?? ''}` },
      });
      if (!response.ok) throw await readProblem(response);
      return response.json() as Promise<AuthIdentity>;
    },
  };
}

export const authApi = createAuthApi();

/** 管理者维护账号有权用于行条件匹配的属性值；以原文保存前导零。 */
export type AccountAttributes = { departmentIds: string[]; storeIds: string[] };
export type PolicyAccount = { id: string; username: string };
const ACCOUNTS_PATH = '/tenant/accounts';
const ATTRIBUTES = '/attributes';
const PUT = 'PUT';

export function createAccountPolicyApi(fetcher?: Fetcher) {
  const request = createHttpClient(fetcher);
  const path = (id: string) => ACCOUNTS_PATH + '/' + encodeURIComponent(id) + ATTRIBUTES;
  return {
    readers: () => request<PolicyAccount[]>(ACCOUNTS_PATH),
    attributes: (id: string) => request<AccountAttributes>(path(id)),
    replace: (id: string, body: AccountAttributes) =>
      request<AccountAttributes>(path(id), { method: PUT, body: JSON.stringify(body) }),
  };
}
