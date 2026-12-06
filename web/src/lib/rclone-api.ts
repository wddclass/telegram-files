import { request } from "@/lib/api";

export type RcloneRemoteStatus =
  | "connected"
  | "logged_out"
  | "expired"
  | "needs_setup";

export type RcloneRemoteSummary = {
  name: string;
  type: string;
  oauth: boolean;
  loggedIn: boolean;
  status: RcloneRemoteStatus;
  needsSetup?: boolean;
  hasRefreshToken?: boolean;
  tokenExpired?: boolean;
  tokenExpiry?: string;
  hasCustomClient?: boolean;
  meta?: Record<string, string>;
};

export type RcloneStatus = {
  available: boolean;
  version: string;
  configPath: string;
  configExists: boolean;
  remotes: RcloneRemoteSummary[];
  error?: string;
};

export type RcloneProviderField = {
  name: string;
  label: string;
  required: boolean;
  secret: boolean;
  placeholder: string;
};

export type RcloneProviderPreset = {
  type: string;
  label: string;
  category: "oauth" | "protocol" | "object" | "local";
  oauth: boolean;
  fields: RcloneProviderField[];
};

export type RcloneProviderOption = {
  type: string;
  label: string;
  oauth: boolean;
};

export type RcloneProvidersResponse = {
  featured: RcloneProviderPreset[];
  all: RcloneProviderOption[];
};

export const FALLBACK_FEATURED_PROVIDERS: RcloneProviderPreset[] = [
  {
    type: "drive",
    label: "Google Drive",
    category: "oauth",
    oauth: true,
    fields: [
      { name: "client_id", label: "Client ID", required: false, secret: false, placeholder: "" },
      { name: "client_secret", label: "Client Secret", required: false, secret: true, placeholder: "" },
      { name: "scope", label: "Scope", required: false, secret: false, placeholder: "drive" },
      { name: "root_folder_id", label: "Root Folder ID", required: false, secret: false, placeholder: "" },
    ],
  },
  {
    type: "onedrive",
    label: "Microsoft OneDrive",
    category: "oauth",
    oauth: true,
    fields: [
      { name: "client_id", label: "Client ID", required: false, secret: false, placeholder: "" },
      { name: "client_secret", label: "Client Secret", required: false, secret: true, placeholder: "" },
      { name: "region", label: "Region", required: false, secret: false, placeholder: "global" },
    ],
  },
  {
    type: "dropbox",
    label: "Dropbox",
    category: "oauth",
    oauth: true,
    fields: [
      { name: "client_id", label: "App Key (Client ID)", required: false, secret: false, placeholder: "" },
      { name: "client_secret", label: "App Secret (Client Secret)", required: false, secret: true, placeholder: "" },
    ],
  },
  {
    type: "box",
    label: "Box",
    category: "oauth",
    oauth: true,
    fields: [
      { name: "client_id", label: "Client ID", required: false, secret: false, placeholder: "" },
      { name: "client_secret", label: "Client Secret", required: false, secret: true, placeholder: "" },
    ],
  },
  {
    type: "pcloud",
    label: "pCloud",
    category: "oauth",
    oauth: true,
    fields: [
      { name: "client_id", label: "Client ID", required: false, secret: false, placeholder: "" },
      { name: "client_secret", label: "Client Secret", required: false, secret: true, placeholder: "" },
      { name: "hostname", label: "Hostname", required: false, secret: false, placeholder: "api.pcloud.com" },
    ],
  },
  {
    type: "yandex",
    label: "Yandex Disk",
    category: "oauth",
    oauth: true,
    fields: [
      { name: "client_id", label: "Client ID", required: false, secret: false, placeholder: "" },
      { name: "client_secret", label: "Client Secret", required: false, secret: true, placeholder: "" },
    ],
  },
  {
    type: "webdav",
    label: "WebDAV / AList / OpenList",
    category: "protocol",
    oauth: false,
    fields: [
      { name: "url", label: "URL", required: true, secret: false, placeholder: "https://example.com/dav" },
      { name: "vendor", label: "Vendor", required: false, secret: false, placeholder: "other" },
      { name: "user", label: "Username", required: false, secret: false, placeholder: "" },
      { name: "pass", label: "Password", required: false, secret: true, placeholder: "" },
    ],
  },
  {
    type: "s3",
    label: "S3 / R2 / OSS / MinIO",
    category: "object",
    oauth: false,
    fields: [
      { name: "provider", label: "Provider", required: false, secret: false, placeholder: "Other" },
      { name: "access_key_id", label: "Access Key ID", required: true, secret: false, placeholder: "" },
      { name: "secret_access_key", label: "Secret Access Key", required: true, secret: true, placeholder: "" },
      { name: "region", label: "Region", required: false, secret: false, placeholder: "" },
      { name: "endpoint", label: "Endpoint", required: false, secret: false, placeholder: "" },
    ],
  },
  {
    type: "sftp",
    label: "SFTP",
    category: "protocol",
    oauth: false,
    fields: [
      { name: "host", label: "Host", required: true, secret: false, placeholder: "" },
      { name: "port", label: "Port", required: false, secret: false, placeholder: "22" },
      { name: "user", label: "Username", required: true, secret: false, placeholder: "" },
      { name: "pass", label: "Password", required: false, secret: true, placeholder: "" },
    ],
  },
  {
    type: "ftp",
    label: "FTP",
    category: "protocol",
    oauth: false,
    fields: [
      { name: "host", label: "Host", required: true, secret: false, placeholder: "" },
      { name: "port", label: "Port", required: false, secret: false, placeholder: "21" },
      { name: "user", label: "Username", required: false, secret: false, placeholder: "" },
      { name: "pass", label: "Password", required: false, secret: true, placeholder: "" },
    ],
  },
  {
    type: "smb",
    label: "SMB / CIFS",
    category: "protocol",
    oauth: false,
    fields: [
      { name: "host", label: "Host", required: true, secret: false, placeholder: "" },
      { name: "port", label: "Port", required: false, secret: false, placeholder: "445" },
      { name: "user", label: "Username", required: false, secret: false, placeholder: "" },
      { name: "pass", label: "Password", required: false, secret: true, placeholder: "" },
    ],
  },
  {
    type: "local",
    label: "Local Filesystem",
    category: "local",
    oauth: false,
    fields: [],
  },
];

export type RcloneAuthQuestionExample = {
  Value: string;
  Help: string;
};

export type RcloneAuthQuestion = {
  Name?: string;
  Help?: string;
  Default?: unknown;
  DefaultStr?: string;
  Type?: string;
  Required?: boolean;
  Exclusive?: boolean;
  IsPassword?: boolean;
  Examples?: RcloneAuthQuestionExample[];
};

export type RcloneAuthSession = {
  sessionId: string;
  remoteName: string;
  type: string;
  status:
    | "starting"
    | "waiting_auth"
    | "needs_input"
    | "completed"
    | "failed"
    | "cancelled";
  authUrl?: string;
  callbackPrefix?: string;
  commandHint?: string;
  error?: string;
  question?: RcloneAuthQuestion;
  stepError?: string;
  remote?: RcloneRemoteSummary;
};

export type RcloneTestResult = {
  ok: boolean;
  authError?: boolean;
  error?: string;
  about?: {
    total?: number;
    used?: number;
    free?: number;
    trashed?: number;
  };
};

export type RcloneDirectoryItem = {
  name: string;
  path: string;
};

export type RcloneBrowseResult = {
  remote: string;
  path: string;
  parentPath: string;
  fullRemote: string;
  directories: RcloneDirectoryItem[];
};

/**
 * 将完整远程目标（如 "gdrive:Telegram/Videos"）拆分为 remoteName 与目录路径。
 */
export function splitRemoteTarget(fullRemote: string): {
  remoteName: string;
  dirPath: string;
} {
  const trimmed = (fullRemote ?? "").trim();
  const colonIdx = trimmed.indexOf(":");
  if (colonIdx <= 0) {
    return { remoteName: "", dirPath: trimmed };
  }
  const remoteName = trimmed.slice(0, colonIdx).trim();
  const rawDir = trimmed.slice(colonIdx + 1).trim();
  const isAbs = rawDir.startsWith("/");
  const clean = rawDir.replace(/^\/+/, "").replace(/\/+$/, "");
  const dirPath = isAbs ? (clean ? `/${clean}` : "/") : clean;
  return { remoteName, dirPath };
}

/**
 * 将 remoteName 与目录路径拼装为标准 rclone 目标格式（如 "gdrive:"、"gdrive:Telegram/Videos" 或 "local:/data"）。
 */
export function joinRemoteTarget(remoteName: string, dirPath: string): string {
  const name = remoteName.trim();
  if (!name) return "";
  const raw = dirPath.trim().replace(/\\/g, "/");
  if (!raw) return `${name}:`;
  const isAbs = raw.startsWith("/");
  const cleanDir = raw.replace(/^\/+/, "").replace(/\/+$/, "");
  if (isAbs) {
    return cleanDir ? `${name}:/${cleanDir}` : `${name}:/`;
  }
  return cleanDir ? `${name}:${cleanDir}` : `${name}:`;
}

function withQuery(path: string, params: Record<string, string | undefined>) {
  const search = new URLSearchParams();
  Object.entries(params).forEach(([k, v]) => {
    if (v !== undefined && v !== "") {
      search.set(k, v);
    }
  });
  const qs = search.toString();
  return qs ? `${path}?${qs}` : path;
}

export async function fetchRcloneStatus(
  configPath?: string,
): Promise<RcloneStatus> {
  return request<RcloneStatus>(withQuery("/rclone/status", { configPath }));
}

export async function fetchRcloneProviders(): Promise<RcloneProvidersResponse> {
  return request<RcloneProvidersResponse>("/rclone/providers");
}

export async function saveRcloneRemote(payload: {
  name: string;
  type: string;
  params?: Record<string, string>;
  configPath?: string;
  update?: boolean;
}): Promise<{ remote: RcloneRemoteSummary }> {
  return request("/rclone/remotes", {
    method: "POST",
    body: JSON.stringify(payload),
  });
}

export async function testRcloneRemote(
  name: string,
  configPath?: string,
): Promise<RcloneTestResult> {
  return request(`/rclone/remotes/${encodeURIComponent(name)}/test`, {
    method: "POST",
    body: JSON.stringify({ configPath }),
  });
}

export async function logoutRcloneRemote(
  name: string,
  configPath?: string,
): Promise<{
  remote: RcloneRemoteSummary;
  remoteRevoked: boolean;
  note?: string;
}> {
  return request(`/rclone/remotes/${encodeURIComponent(name)}/logout`, {
    method: "POST",
    body: JSON.stringify({ configPath }),
  });
}

export async function deleteRcloneRemote(
  name: string,
  configPath?: string,
): Promise<{ deleted: boolean; name: string }> {
  return request(`/rclone/remotes/${encodeURIComponent(name)}/delete`, {
    method: "POST",
    body: JSON.stringify({ configPath }),
  });
}

export async function startRcloneAuth(payload: {
  name: string;
  type?: string;
  params?: Record<string, string>;
  configPath?: string;
}): Promise<RcloneAuthSession> {
  return request("/rclone/auth/start", {
    method: "POST",
    body: JSON.stringify(payload),
  });
}

export async function getRcloneAuthSession(
  sessionId: string,
): Promise<RcloneAuthSession> {
  return request(`/rclone/auth/${encodeURIComponent(sessionId)}`);
}

export async function submitRcloneAuthCallback(
  sessionId: string,
  callbackUrl: string,
): Promise<RcloneAuthSession> {
  return request(`/rclone/auth/${encodeURIComponent(sessionId)}/callback`, {
    method: "POST",
    body: JSON.stringify({ callbackUrl }),
  });
}

export async function submitRcloneAuthToken(
  sessionId: string,
  token: string,
): Promise<RcloneAuthSession> {
  return request(`/rclone/auth/${encodeURIComponent(sessionId)}/token`, {
    method: "POST",
    body: JSON.stringify({ token }),
  });
}

export async function continueRcloneAuth(
  sessionId: string,
  answer: string,
): Promise<RcloneAuthSession> {
  return request(`/rclone/auth/${encodeURIComponent(sessionId)}/continue`, {
    method: "POST",
    body: JSON.stringify({ answer }),
  });
}

export async function cancelRcloneAuth(
  sessionId: string,
): Promise<RcloneAuthSession> {
  return request(`/rclone/auth/${encodeURIComponent(sessionId)}/cancel`, {
    method: "POST",
    body: JSON.stringify({}),
  });
}

export async function browseRcloneDirectories(params: {
  remote: string;
  path?: string;
  configPath?: string;
}): Promise<RcloneBrowseResult> {
  return request<RcloneBrowseResult>(
    withQuery("/rclone/browse", {
      remote: params.remote,
      path: params.path,
      configPath: params.configPath,
    }),
  );
}

export async function createRcloneDirectory(payload: {
  remote: string;
  path?: string;
  name: string;
  configPath?: string;
}): Promise<{ name: string; path: string; fullRemote: string }> {
  return request("/rclone/mkdir", {
    method: "POST",
    body: JSON.stringify(payload),
  });
}

export async function importRcloneConfig(payload: {
  content: string;
  replace?: boolean;
  configPath?: string;
}): Promise<{ remotes: RcloneRemoteSummary[] }> {
  return request("/rclone/config/import", {
    method: "POST",
    body: JSON.stringify(payload),
  });
}
