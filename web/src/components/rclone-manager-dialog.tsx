"use client";

import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { Textarea } from "@/components/ui/textarea";
import { Badge } from "@/components/ui/badge";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@/components/ui/select";
import { RadioGroup, RadioGroupItem } from "@/components/ui/radio-group";
import { Checkbox } from "@/components/ui/checkbox";
import {
  AlertCircle,
  ArrowLeft,
  CheckCircle2,
  Cloud,
  Copy,
  ExternalLink,
  FolderOpen,
  HardDrive,
  KeyRound,
  Loader2,
  LogIn,
  LogOut,
  Plus,
  RefreshCw,
  Settings2,
  ShieldAlert,
  Trash2,
  Upload,
  Wifi,
} from "lucide-react";
import {
  FALLBACK_FEATURED_PROVIDERS,
  cancelRcloneAuth,
  continueRcloneAuth,
  deleteRcloneRemote,
  fetchRcloneProviders,
  fetchRcloneStatus,
  getRcloneAuthSession,
  importRcloneConfig,
  logoutRcloneRemote,
  saveRcloneRemote,
  startRcloneAuth,
  submitRcloneAuthCallback,
  submitRcloneAuthToken,
  testRcloneRemote,
  type RcloneAuthSession,
  type RcloneProviderPreset,
  type RcloneProvidersResponse,
  type RcloneRemoteSummary,
  type RcloneStatus,
  type RcloneTestResult,
} from "@/lib/rclone-api";
import { useTranslations } from "next-intl";
import { useToast } from "@/hooks/use-toast";
import { useCopyToClipboard } from "@/hooks/use-copy-to-clipboard";

type ManagerView = "list" | "create" | "auth" | "import";

type RcloneManagerDialogProps = {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  configPath?: string;
  activeRemoteName?: string;
  initialReloginRemote?: string | null;
  onStatusChanged?: (status: RcloneStatus) => void;
  onSelectRemote?: (remoteName: string, openBrowser?: boolean) => void;
};

function formatBytes(bytes?: number): string {
  if (bytes === undefined || bytes === null || Number.isNaN(bytes) || bytes < 0) {
    return "";
  }
  const units = ["B", "KB", "MB", "GB", "TB", "PB"];
  let value = bytes;
  let idx = 0;
  while (value >= 1024 && idx < units.length - 1) {
    value /= 1024;
    idx += 1;
  }
  return `${value.toFixed(value >= 100 ? 0 : 1)} ${units[idx]}`;
}

export default function RcloneManagerDialog({
  open,
  onOpenChange,
  configPath,
  activeRemoteName,
  initialReloginRemote,
  onStatusChanged,
  onSelectRemote,
}: RcloneManagerDialogProps) {
  const t = useTranslations("rclone");
  const tCommon = useTranslations("common");
  const { toast } = useToast();
  const [, copyToClipboard] = useCopyToClipboard();

  const [view, setView] = useState<ManagerView>("list");
  const [status, setStatus] = useState<RcloneStatus | null>(null);
  const [providers, setProviders] = useState<RcloneProvidersResponse | null>(
    null,
  );
  const [loadingStatus, setLoadingStatus] = useState(false);

  // 网盘测试结果 & 操作加载态
  const [testResults, setTestResults] = useState<
    Record<string, RcloneTestResult>
  >({});
  const [busyRemote, setBusyRemote] = useState<string | null>(null);
  const [confirmDelete, setConfirmDelete] = useState<string | null>(null);

  // 新增/编辑表单状态
  const [editingExisting, setEditingExisting] = useState(false);
  const [remoteNameInput, setRemoteNameInput] = useState("");
  const [selectedType, setSelectedType] = useState("drive");
  const [useOtherProvider, setUseOtherProvider] = useState(false);
  const [formParams, setFormParams] = useState<Record<string, string>>({});
  const [customParamPairs, setCustomParamPairs] = useState<
    Array<{ key: string; value: string }>
  >([]);
  const [showAdvancedOAuth, setShowAdvancedOAuth] = useState(false);
  const [savingRemote, setSavingRemote] = useState(false);

  // OAuth 授权会话状态
  const [authSession, setAuthSession] = useState<RcloneAuthSession | null>(null);
  const [callbackInput, setCallbackInput] = useState("");
  const [tokenInput, setTokenInput] = useState("");
  const [showManualToken, setShowManualToken] = useState(false);
  const [submittingAuth, setSubmittingAuth] = useState(false);
  const [questionAnswer, setQuestionAnswer] = useState("");

  // 导入 rclone.conf 状态
  const [importContent, setImportContent] = useState("");
  const [importReplace, setImportReplace] = useState(false);
  const [importing, setImporting] = useState(false);

  const activeSessionIdRef = useRef<string | null>(null);
  const handledInitialReloginRef = useRef<string | null>(null);
  const providersLoadedRef = useRef(false);
  const onStatusChangedRef = useRef(onStatusChanged);
  onStatusChangedRef.current = onStatusChanged;

  const refreshStatus = useCallback(async () => {
    setLoadingStatus(true);
    try {
      const next = await fetchRcloneStatus(configPath);
      setStatus(next);
      onStatusChangedRef.current?.(next);
      return next;
    } catch (err) {
      toast({
        variant: "error",
        title: t("errors.loadStatusFailed"),
        description: err instanceof Error ? err.message : undefined,
      });
      return null;
    } finally {
      setLoadingStatus(false);
    }
  }, [configPath, t, toast]);

  const loadProviders = useCallback(async () => {
    if (providersLoadedRef.current) return;
    try {
      const data = await fetchRcloneProviders();
      providersLoadedRef.current = true;
      setProviders(data);
    } catch {
      // 后端不可用时使用内置精选列表降级
    }
  }, []);

  const cancelActiveAuthIfNeeded = useCallback(async () => {
    const sid = activeSessionIdRef.current;
    if (!sid) return;
    activeSessionIdRef.current = null;
    try {
      await cancelRcloneAuth(sid);
    } catch {
      // 忽略清理失败
    }
  }, []);

  const beginOAuthLogin = useCallback(
    async (
      name: string,
      type?: string,
      params?: Record<string, string>,
    ) => {
      await cancelActiveAuthIfNeeded();
      setCallbackInput("");
      setTokenInput("");
      setShowManualToken(false);
      setQuestionAnswer("");
      setSubmittingAuth(true);
      setView("auth");
      try {
        const session = await startRcloneAuth({
          name,
          type,
          params,
          configPath,
        });
        setAuthSession(session);
        if (
          session.status === "starting" ||
          session.status === "waiting_auth"
        ) {
          activeSessionIdRef.current = session.sessionId;
        }
        if (session.status === "completed") {
          await refreshStatus();
        }
      } catch (err) {
        setAuthSession({
          sessionId: "",
          remoteName: name,
          type: type ?? "",
          status: "failed",
          error:
            err instanceof Error ? err.message : t("auth.startFailed"),
        });
      } finally {
        setSubmittingAuth(false);
      }
    },
    [cancelActiveAuthIfNeeded, configPath, refreshStatus, t],
  );

  const featuredPresets = useMemo(
    () =>
      providers?.featured && providers.featured.length > 0
        ? providers.featured
        : FALLBACK_FEATURED_PROVIDERS,
    [providers],
  );

  const openEditRemote = useCallback(
    (remote: RcloneRemoteSummary) => {
      setEditingExisting(true);
      setRemoteNameInput(remote.name);
      setSelectedType(remote.type || "drive");
      const isFeatured = featuredPresets.some((p) => p.type === remote.type);
      setUseOtherProvider(!isFeatured && Boolean(remote.type));
      const initial: Record<string, string> = {};
      if (remote.meta) {
        Object.entries(remote.meta).forEach(([k, v]) => {
          initial[k] = v;
        });
      }
      setFormParams(initial);
      setCustomParamPairs([]);
      setShowAdvancedOAuth(Boolean(remote.hasCustomClient));
      setView("create");
    },
    [featuredPresets],
  );

  const openActionsRef = useRef({
    loadProviders,
    refreshStatus,
    cancelActiveAuthIfNeeded,
    beginOAuthLogin,
    openEditRemote,
  });
  openActionsRef.current = {
    loadProviders,
    refreshStatus,
    cancelActiveAuthIfNeeded,
    beginOAuthLogin,
    openEditRemote,
  };

  // 仅在弹窗打开/关闭或指定重登目标变化时初始化，避免子视图被意外重置
  useEffect(() => {
    const actions = openActionsRef.current;
    if (!open) {
      handledInitialReloginRef.current = null;
      void actions.cancelActiveAuthIfNeeded();
      return;
    }
    setView("list");
    setConfirmDelete(null);
    void actions.loadProviders();
    void actions.refreshStatus().then((loaded) => {
      if (
        initialReloginRemote &&
        handledInitialReloginRef.current !== initialReloginRemote
      ) {
        handledInitialReloginRef.current = initialReloginRemote;
        const found = loaded?.remotes.find(
          (item) => item.name === initialReloginRemote,
        );
        if (found) {
          if (found.oauth) {
            void openActionsRef.current.beginOAuthLogin(found.name, found.type);
          } else {
            openActionsRef.current.openEditRemote(found);
          }
        }
      }
    });
  }, [open, initialReloginRemote]);

  // 当授权处于 starting / waiting_auth 时轮询后端状态（兼容本机自动回调）
  useEffect(() => {
    if (
      !open ||
      view !== "auth" ||
      !authSession?.sessionId ||
      (authSession.status !== "starting" &&
        authSession.status !== "waiting_auth")
    ) {
      return;
    }
    const timer = window.setInterval(() => {
      void getRcloneAuthSession(authSession.sessionId)
        .then((next) => {
          setAuthSession(next);
          if (next.status === "completed") {
            activeSessionIdRef.current = null;
            void refreshStatus();
          } else if (
            next.status === "failed" ||
            next.status === "cancelled" ||
            next.status === "needs_input"
          ) {
            activeSessionIdRef.current = null;
          }
        })
        .catch(() => {
          // 轮询遇瞬时异常时忽略
        });
    }, 1500);
    return () => window.clearInterval(timer);
  }, [open, view, authSession?.sessionId, authSession?.status, refreshStatus]);

  // 当进入 needs_input 问题步骤时，自动填充默认选项
  useEffect(() => {
    if (authSession?.status === "needs_input" && authSession.question) {
      const q = authSession.question;
      if (q.DefaultStr !== undefined && q.DefaultStr !== "") {
        setQuestionAnswer(q.DefaultStr);
      } else if (q.Default !== undefined && q.Default !== null) {
        setQuestionAnswer(String(q.Default));
      } else if (q.Examples && q.Examples.length > 0 && q.Examples[0]) {
        setQuestionAnswer(q.Examples[0].Value);
      } else {
        setQuestionAnswer("");
      }
    }
  }, [authSession?.status, authSession?.question]);

  const currentPreset: RcloneProviderPreset | undefined = useMemo(
    () => featuredPresets.find((p) => p.type === selectedType),
    [featuredPresets, selectedType],
  );

  const selectedProviderIsOAuth = useMemo(() => {
    if (currentPreset) return currentPreset.oauth;
    const found = providers?.all.find((p) => p.type === selectedType);
    return found?.oauth ?? false;
  }, [currentPreset, providers, selectedType]);

  const providerLabel = useCallback(
    (type: string) => {
      const preset = featuredPresets.find((p) => p.type === type);
      if (preset) return preset.label;
      const item = providers?.all.find((p) => p.type === type);
      return item?.label ? `${item.label} (${type})` : type;
    },
    [featuredPresets, providers],
  );

  const openCreateRemote = () => {
    setEditingExisting(false);
    setRemoteNameInput("");
    setSelectedType("drive");
    setUseOtherProvider(false);
    setFormParams({});
    setCustomParamPairs([]);
    setShowAdvancedOAuth(false);
    setView("create");
  };

  const handleSaveRemoteForm = async (e: React.FormEvent) => {
    e.preventDefault();
    const trimmedName = remoteNameInput.trim();
    if (!trimmedName) {
      toast({
        variant: "error",
        title: t("create.nameRequired"),
      });
      return;
    }

    const params: Record<string, string> = {};
    Object.entries(formParams).forEach(([k, v]) => {
      if (v.trim() !== "") {
        params[k] = v.trim();
      }
    });
    customParamPairs.forEach((pair) => {
      if (pair.key.trim() && pair.value.trim()) {
        params[pair.key.trim()] = pair.value.trim();
      }
    });

    if (selectedProviderIsOAuth) {
      await beginOAuthLogin(trimmedName, selectedType, params);
      return;
    }

    setSavingRemote(true);
    try {
      await saveRcloneRemote({
        name: trimmedName,
        type: selectedType,
        params,
        configPath,
        update: editingExisting,
      });
      toast({
        title: editingExisting
          ? t("messages.remoteUpdated", { name: trimmedName })
          : t("messages.remoteCreated", { name: trimmedName }),
      });
      await refreshStatus();
      setView("list");
    } catch (err) {
      toast({
        variant: "error",
        title: t("errors.saveFailed"),
        description: err instanceof Error ? err.message : undefined,
      });
    } finally {
      setSavingRemote(false);
    }
  };

  const handleTestRemote = async (remoteName: string) => {
    setBusyRemote(remoteName);
    try {
      const res = await testRcloneRemote(remoteName, configPath);
      setTestResults((prev) => ({ ...prev, [remoteName]: res }));
      if (res.ok) {
        toast({ title: t("messages.testOk", { name: remoteName }) });
      } else {
        toast({
          variant: "error",
          title: res.authError
            ? t("messages.testAuthFailed", { name: remoteName })
            : t("messages.testFailed", { name: remoteName }),
          description: res.error,
        });
      }
    } catch (err) {
      toast({
        variant: "error",
        title: t("messages.testFailed", { name: remoteName }),
        description: err instanceof Error ? err.message : undefined,
      });
    } finally {
      setBusyRemote(null);
    }
  };

  const handleLogoutRemote = async (remote: RcloneRemoteSummary) => {
    setBusyRemote(remote.name);
    try {
      await logoutRcloneRemote(remote.name, configPath);
      setTestResults((prev) => {
        const copy = { ...prev };
        delete copy[remote.name];
        return copy;
      });
      toast({
        title: t("messages.loggedOut", { name: remote.name }),
        description: t("messages.loggedOutHint"),
      });
      await refreshStatus();
    } catch (err) {
      toast({
        variant: "error",
        title: t("errors.logoutFailed"),
        description: err instanceof Error ? err.message : undefined,
      });
    } finally {
      setBusyRemote(null);
    }
  };

  const handleDeleteRemote = async (remoteName: string) => {
    setBusyRemote(remoteName);
    try {
      await deleteRcloneRemote(remoteName, configPath);
      setConfirmDelete(null);
      setTestResults((prev) => {
        const copy = { ...prev };
        delete copy[remoteName];
        return copy;
      });
      toast({ title: t("messages.deleted", { name: remoteName }) });
      await refreshStatus();
    } catch (err) {
      toast({
        variant: "error",
        title: t("errors.deleteFailed"),
        description: err instanceof Error ? err.message : undefined,
      });
    } finally {
      setBusyRemote(null);
    }
  };

  const handleSubmitCallback = async () => {
    if (!authSession?.sessionId || !callbackInput.trim()) return;
    setSubmittingAuth(true);
    try {
      const next = await submitRcloneAuthCallback(
        authSession.sessionId,
        callbackInput.trim(),
      );
      setAuthSession(next);
      if (next.status === "completed") {
        activeSessionIdRef.current = null;
        toast({
          title: t("auth.loginSuccess", { name: next.remoteName }),
        });
        await refreshStatus();
      } else if (next.status === "needs_input") {
        activeSessionIdRef.current = null;
      }
    } catch (err) {
      toast({
        variant: "error",
        title: t("auth.callbackFailed"),
        description: err instanceof Error ? err.message : undefined,
      });
    } finally {
      setSubmittingAuth(false);
    }
  };

  const handleSubmitManualToken = async () => {
    if (!authSession?.sessionId || !tokenInput.trim()) return;
    setSubmittingAuth(true);
    try {
      const next = await submitRcloneAuthToken(
        authSession.sessionId,
        tokenInput.trim(),
      );
      setAuthSession(next);
      activeSessionIdRef.current = null;
      if (next.status === "completed") {
        toast({
          title: t("auth.loginSuccess", { name: next.remoteName }),
        });
        await refreshStatus();
      }
    } catch (err) {
      toast({
        variant: "error",
        title: t("auth.tokenFailed"),
        description: err instanceof Error ? err.message : undefined,
      });
    } finally {
      setSubmittingAuth(false);
    }
  };

  const handleContinueQuestion = async () => {
    if (!authSession?.sessionId) return;
    setSubmittingAuth(true);
    try {
      const next = await continueRcloneAuth(
        authSession.sessionId,
        questionAnswer,
      );
      setAuthSession(next);
      if (next.status === "completed") {
        toast({
          title: t("auth.loginSuccess", { name: next.remoteName }),
        });
        await refreshStatus();
      }
    } catch (err) {
      toast({
        variant: "error",
        title: t("auth.continueFailed"),
        description: err instanceof Error ? err.message : undefined,
      });
    } finally {
      setSubmittingAuth(false);
    }
  };

  const handleImportConfig = async () => {
    if (!importContent.trim()) return;
    setImporting(true);
    try {
      await importRcloneConfig({
        content: importContent,
        replace: importReplace,
        configPath,
      });
      toast({ title: t("import.success") });
      setImportContent("");
      await refreshStatus();
      setView("list");
    } catch (err) {
      toast({
        variant: "error",
        title: t("import.failed"),
        description: err instanceof Error ? err.message : undefined,
      });
    } finally {
      setImporting(false);
    }
  };

  const renderStatusBadge = (remote: RcloneRemoteSummary) => {
    if (remote.status === "connected") {
      return (
        <Badge
          variant="outline"
          className="border-emerald-500/40 bg-emerald-500/10 text-emerald-700 dark:text-emerald-300"
        >
          <span className="mr-1.5 inline-block h-1.5 w-1.5 rounded-full bg-emerald-500" />
          {t("status.connected")}
        </Badge>
      );
    }
    if (remote.status === "needs_setup") {
      return (
        <Badge
          variant="outline"
          className="border-amber-500/40 bg-amber-500/10 text-amber-700 dark:text-amber-300"
        >
          <span className="mr-1.5 inline-block h-1.5 w-1.5 rounded-full bg-amber-500" />
          {t("status.needsSetup")}
        </Badge>
      );
    }
    if (remote.status === "expired") {
      return (
        <Badge
          variant="outline"
          className="border-destructive/40 bg-destructive/10 text-destructive"
        >
          <span className="mr-1.5 inline-block h-1.5 w-1.5 rounded-full bg-destructive" />
          {t("status.expired")}
        </Badge>
      );
    }
    return (
      <Badge
        variant="outline"
        className="border-amber-500/40 bg-amber-500/10 text-amber-700 dark:text-amber-300"
      >
        <span className="mr-1.5 inline-block h-1.5 w-1.5 rounded-full bg-amber-500" />
        {t("status.loggedOut")}
      </Badge>
    );
  };

  const isAuthInProgress =
    view === "auth" &&
    (authSession?.status === "starting" ||
      authSession?.status === "waiting_auth" ||
      authSession?.status === "needs_input");

  return (
    <Dialog
      open={open}
      onOpenChange={(nextOpen) => {
        if (!nextOpen) {
          void cancelActiveAuthIfNeeded();
        }
        onOpenChange(nextOpen);
      }}
    >
      <DialogContent
        className="flex max-h-[88vh] w-[95vw] max-w-2xl flex-col overflow-hidden"
        onPointerDownOutside={(e) => {
          if (isAuthInProgress) e.preventDefault();
        }}
        onInteractOutside={(e) => {
          if (isAuthInProgress) e.preventDefault();
        }}
      >
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2">
            <Cloud className="h-5 w-5" />
            {t("manager.title")}
          </DialogTitle>
          <DialogDescription>{t("manager.description")}</DialogDescription>
        </DialogHeader>

        {/* 顶部运行环境摘要栏 */}
        <div className="flex flex-wrap items-center justify-between gap-2 rounded-md border bg-muted/40 px-3 py-2 text-xs">
          <div className="flex min-w-0 flex-wrap items-center gap-2">
            {status?.available ? (
              <span className="inline-flex items-center gap-1 font-medium text-emerald-700 dark:text-emerald-400">
                <CheckCircle2 className="h-3.5 w-3.5" />
                {status.version || "rclone"}
              </span>
            ) : (
              <span className="inline-flex items-center gap-1 font-medium text-destructive">
                <AlertCircle className="h-3.5 w-3.5" />
                {t("manager.rcloneMissing")}
              </span>
            )}
            <span className="text-muted-foreground">|</span>
            <span
              className="max-w-[300px] truncate font-mono text-muted-foreground"
              title={status?.configPath ?? configPath}
            >
              {status?.configPath ?? configPath}
            </span>
          </div>
          <Button
            type="button"
            variant="ghost"
            size="sm"
            className="h-7 gap-1 px-2 text-xs"
            disabled={loadingStatus}
            onClick={() => void refreshStatus()}
          >
            <RefreshCw
              className={`h-3.5 w-3.5 ${loadingStatus ? "animate-spin" : ""}`}
            />
            {t("actions.refresh")}
          </Button>
        </div>

        {/* 主内容区域 */}
        <div className="flex-1 overflow-y-auto pr-1">
          {/* 视图 1：网盘列表 */}
          {view === "list" && (
            <div className="space-y-3 py-1">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <p className="text-sm font-medium">
                  {t("manager.configuredCount", {
                    count: status?.remotes.length ?? 0,
                  })}
                </p>
                <div className="flex items-center gap-2">
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    className="gap-1.5"
                    onClick={() => {
                      setImportContent("");
                      setImportReplace(false);
                      setView("import");
                    }}
                  >
                    <Upload className="h-3.5 w-3.5" />
                    {t("actions.importConfig")}
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    className="gap-1.5"
                    disabled={status?.available === false}
                    onClick={openCreateRemote}
                  >
                    <Plus className="h-3.5 w-3.5" />
                    {t("actions.addRemote")}
                  </Button>
                </div>
              </div>

              {status?.error && (
                <div className="flex items-start gap-2 rounded-md border border-destructive/30 bg-destructive/10 p-3 text-xs text-destructive">
                  <AlertCircle className="mt-0.5 h-4 w-4 shrink-0" />
                  <span className="break-all">{status.error}</span>
                </div>
              )}

              {loadingStatus && !status ? (
                <div className="flex h-40 items-center justify-center gap-2 text-sm text-muted-foreground">
                  <Loader2 className="h-4 w-4 animate-spin" />
                  {tCommon("loading")}
                </div>
              ) : !status?.remotes.length ? (
                <div className="flex flex-col items-center justify-center gap-2 rounded-md border border-dashed py-10 text-center">
                  <HardDrive className="h-9 w-9 text-muted-foreground/40" />
                  <p className="text-sm font-medium">{t("manager.empty")}</p>
                  <p className="max-w-sm text-xs text-muted-foreground">
                    {t("manager.emptyHint")}
                  </p>
                  <Button
                    type="button"
                    size="sm"
                    className="mt-2 gap-1.5"
                    disabled={status?.available === false}
                    onClick={openCreateRemote}
                  >
                    <Plus className="h-4 w-4" />
                    {t("actions.addRemote")}
                  </Button>
                </div>
              ) : (
                <div className="space-y-3">
                  {status.remotes.map((remote) => {
                    const isBusy = busyRemote === remote.name;
                    const isCurrent = activeRemoteName === remote.name;
                    const testResult = testResults[remote.name];
                    const isConfirmingDelete = confirmDelete === remote.name;

                    return (
                      <div
                        key={remote.name}
                        className={`rounded-lg border p-3.5 transition-colors ${
                          isCurrent
                            ? "border-primary/50 bg-primary/5"
                            : "bg-card"
                        }`}
                      >
                        <div className="flex flex-wrap items-start justify-between gap-2">
                          <div className="space-y-1">
                            <div className="flex flex-wrap items-center gap-2">
                              <span className="font-mono text-sm font-semibold">
                                {remote.name}
                              </span>
                              <Badge variant="secondary" className="text-xs">
                                {providerLabel(remote.type)}
                              </Badge>
                              {renderStatusBadge(remote)}
                              {isCurrent && (
                                <Badge variant="default" className="text-xs">
                                  {t("status.activeTarget")}
                                </Badge>
                              )}
                            </div>
                            <div className="flex flex-wrap gap-x-3 gap-y-0.5 text-xs text-muted-foreground">
                              {remote.meta?.url && (
                                <span className="max-w-[260px] truncate">
                                  {remote.meta.url}
                                </span>
                              )}
                              {remote.meta?.host && (
                                <span>
                                  {remote.meta.host}
                                  {remote.meta.port ? `:${remote.meta.port}` : ""}
                                </span>
                              )}
                              {remote.meta?.endpoint && (
                                <span className="max-w-[240px] truncate">
                                  {remote.meta.endpoint}
                                </span>
                              )}
                              {remote.meta?.drive_type && (
                                <span>Drive: {remote.meta.drive_type}</span>
                              )}
                              {remote.oauth && remote.loggedIn && (
                                <span>
                                  {remote.hasRefreshToken
                                    ? t("status.autoRefresh")
                                    : t("status.noRefreshToken")}
                                </span>
                              )}
                            </div>
                          </div>
                        </div>

                        {/* 连通性测试结果条 */}
                        {testResult && (
                          <div
                            className={`mt-2.5 rounded-md px-2.5 py-2 text-xs ${
                              testResult.ok
                                ? "bg-emerald-500/10 text-emerald-800 dark:text-emerald-300"
                                : "bg-destructive/10 text-destructive"
                            }`}
                          >
                            {testResult.ok ? (
                              <div className="flex flex-wrap items-center justify-between gap-2">
                                <span className="inline-flex items-center gap-1 font-medium">
                                  <CheckCircle2 className="h-3.5 w-3.5" />
                                  {t("messages.connectionOk")}
                                </span>
                                {testResult.about?.total !== undefined && (
                                  <span>
                                    {t("messages.storageUsage", {
                                      used: formatBytes(testResult.about.used),
                                      total: formatBytes(testResult.about.total),
                                    })}
                                  </span>
                                )}
                              </div>
                            ) : (
                              <div className="space-y-1">
                                <p className="flex items-center gap-1 font-medium">
                                  <ShieldAlert className="h-3.5 w-3.5 shrink-0" />
                                  {testResult.authError
                                    ? t("messages.authExpiredPrompt")
                                    : t("messages.connectionFailed")}
                                </p>
                                {testResult.error && (
                                  <p className="break-all opacity-90">
                                    {testResult.error}
                                  </p>
                                )}
                              </div>
                            )}
                          </div>
                        )}

                        {/* 操作按钮组 */}
                        <div className="mt-3 flex flex-wrap items-center gap-2">
                          {/* 登录 / 重新登录（核心按钮） */}
                          {remote.oauth ? (
                            <Button
                              type="button"
                              size="sm"
                              variant={
                                remote.status === "connected"
                                  ? "outline"
                                  : "default"
                              }
                              className="h-8 gap-1.5 text-xs"
                              disabled={isBusy}
                              onClick={() =>
                                void beginOAuthLogin(remote.name, remote.type)
                              }
                            >
                              <LogIn className="h-3.5 w-3.5" />
                              {remote.loggedIn
                                ? t("actions.relogin")
                                : t("actions.login")}
                            </Button>
                          ) : (
                            <Button
                              type="button"
                              size="sm"
                              variant={
                                remote.loggedIn ? "outline" : "default"
                              }
                              className="h-8 gap-1.5 text-xs"
                              disabled={isBusy}
                              onClick={() => openEditRemote(remote)}
                            >
                              <Settings2 className="h-3.5 w-3.5" />
                              {remote.loggedIn
                                ? t("actions.editCredentials")
                                : t("actions.login")}
                            </Button>
                          )}

                          {/* 使用并选择目录 */}
                          {onSelectRemote && (
                            <Button
                              type="button"
                              size="sm"
                              variant="outline"
                              className="h-8 gap-1.5 text-xs"
                              disabled={isBusy || !remote.loggedIn}
                              onClick={() => {
                                onSelectRemote(remote.name, true);
                                onOpenChange(false);
                              }}
                            >
                              <FolderOpen className="h-3.5 w-3.5" />
                              {t("actions.chooseDir")}
                            </Button>
                          )}

                          {/* 测试连接 */}
                          <Button
                            type="button"
                            size="sm"
                            variant="outline"
                            className="h-8 gap-1.5 text-xs"
                            disabled={isBusy || !remote.loggedIn}
                            onClick={() => void handleTestRemote(remote.name)}
                          >
                            {isBusy ? (
                              <Loader2 className="h-3.5 w-3.5 animate-spin" />
                            ) : (
                              <Wifi className="h-3.5 w-3.5" />
                            )}
                            {t("actions.test")}
                          </Button>

                          {/* 登出 */}
                          {remote.loggedIn && remote.type !== "local" && (
                            <Button
                              type="button"
                              size="sm"
                              variant="outline"
                              className="h-8 gap-1.5 text-xs text-amber-700 hover:text-amber-800 dark:text-amber-400"
                              disabled={isBusy}
                              onClick={() => void handleLogoutRemote(remote)}
                            >
                              <LogOut className="h-3.5 w-3.5" />
                              {t("actions.logout")}
                            </Button>
                          )}

                          {/* 删除（内联二次确认） */}
                          {isConfirmingDelete ? (
                            <div className="ml-auto flex items-center gap-1.5">
                              <Button
                                type="button"
                                size="sm"
                                variant="destructive"
                                className="h-8 text-xs"
                                disabled={isBusy}
                                onClick={() =>
                                  void handleDeleteRemote(remote.name)
                                }
                              >
                                {t("actions.confirmDelete")}
                              </Button>
                              <Button
                                type="button"
                                size="sm"
                                variant="ghost"
                                className="h-8 text-xs"
                                onClick={() => setConfirmDelete(null)}
                              >
                                {tCommon("cancel")}
                              </Button>
                            </div>
                          ) : (
                            <Button
                              type="button"
                              size="sm"
                              variant="ghost"
                              className="ml-auto h-8 gap-1 text-xs text-destructive hover:text-destructive"
                              disabled={isBusy}
                              onClick={() => setConfirmDelete(remote.name)}
                            >
                              <Trash2 className="h-3.5 w-3.5" />
                              {tCommon("delete")}
                            </Button>
                          )}
                        </div>
                      </div>
                    );
                  })}
                </div>
              )}
            </div>
          )}

          {/* 视图 2：新增 / 编辑网盘 */}
          {view === "create" && (
            <form onSubmit={handleSaveRemoteForm} className="space-y-4 py-1">
              <div className="flex items-center gap-2">
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  className="h-8 gap-1 px-2"
                  onClick={() => setView("list")}
                >
                  <ArrowLeft className="h-4 w-4" />
                  {tCommon("back")}
                </Button>
                <h3 className="text-sm font-semibold">
                  {editingExisting
                    ? t("create.editTitle", { name: remoteNameInput })
                    : t("create.addTitle")}
                </h3>
              </div>

              <div className="space-y-1.5">
                <Label htmlFor="rclone-new-name">{t("create.nameLabel")}</Label>
                <Input
                  id="rclone-new-name"
                  value={remoteNameInput}
                  disabled={editingExisting}
                  placeholder="gdrive / onedrive / dropbox"
                  onChange={(e) => setRemoteNameInput(e.target.value)}
                />
                <p className="text-xs text-muted-foreground">
                  {t("create.nameHint")}
                </p>
              </div>

              {/* 网盘类型选择 */}
              <div className="space-y-2">
                <div className="flex items-center justify-between">
                  <Label>{t("create.typeLabel")}</Label>
                  {providers?.all && providers.all.length > 0 && (
                    <button
                      type="button"
                      className="text-xs text-primary underline-offset-4 hover:underline"
                      onClick={() => setUseOtherProvider((prev) => !prev)}
                    >
                      {useOtherProvider
                        ? t("create.showCommonTypes")
                        : t("create.showAllTypes", {
                            count: providers.all.length,
                          })}
                    </button>
                  )}
                </div>

                {!useOtherProvider ? (
                  <div className="grid grid-cols-2 gap-2 sm:grid-cols-3">
                    {featuredPresets.map((preset) => {
                      const active = selectedType === preset.type;
                      return (
                        <button
                          key={preset.type}
                          type="button"
                          onClick={() => {
                            setSelectedType(preset.type);
                            setFormParams({});
                          }}
                          className={`flex flex-col items-start gap-1 rounded-md border p-2.5 text-left transition-colors ${
                            active
                              ? "border-primary bg-primary/10"
                              : "hover:bg-accent"
                          }`}
                        >
                          <div className="flex w-full items-center justify-between gap-1">
                            <span className="truncate text-xs font-semibold">
                              {preset.label}
                            </span>
                            {preset.oauth && (
                              <Badge
                                variant="secondary"
                                className="px-1 py-0 text-[10px]"
                              >
                                OAuth
                              </Badge>
                            )}
                          </div>
                          <span className="font-mono text-[11px] text-muted-foreground">
                            {preset.type}
                          </span>
                        </button>
                      );
                    })}
                  </div>
                ) : (
                  <Select
                    value={selectedType}
                    onValueChange={(val) => {
                      setSelectedType(val);
                      setFormParams({});
                    }}
                  >
                    <SelectTrigger>
                      <SelectValue placeholder={t("create.selectTypePlaceholder")} />
                    </SelectTrigger>
                    <SelectContent className="max-h-72">
                      {(providers?.all ?? []).map((p) => (
                        <SelectItem key={p.type} value={p.type}>
                          {p.label} ({p.type})
                        </SelectItem>
                      ))}
                    </SelectContent>
                  </Select>
                )}
              </div>

              {/* OAuth 网盘说明与可选高级参数 */}
              {selectedProviderIsOAuth ? (
                <div className="space-y-3 rounded-md border bg-muted/30 p-3">
                  <p className="text-xs text-muted-foreground">
                    {t("create.oauthHint")}
                  </p>
                  <button
                    type="button"
                    className="text-xs font-medium text-primary hover:underline"
                    onClick={() => setShowAdvancedOAuth((prev) => !prev)}
                  >
                    {showAdvancedOAuth
                      ? t("create.hideAdvanced")
                      : t("create.showAdvanced")}
                  </button>
                  {showAdvancedOAuth && currentPreset && (
                    <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
                      {currentPreset.fields.map((field) => (
                        <div key={field.name} className="space-y-1">
                          <Label className="text-xs">{field.label}</Label>
                          <Input
                            type={field.secret ? "password" : "text"}
                            value={formParams[field.name] ?? ""}
                            placeholder={field.placeholder}
                            onChange={(e) =>
                              setFormParams((prev) => ({
                                ...prev,
                                [field.name]: e.target.value,
                              }))
                            }
                          />
                        </div>
                      ))}
                    </div>
                  )}
                </div>
              ) : (
                <div className="space-y-3 rounded-md border p-3">
                  {currentPreset && currentPreset.fields.length > 0 ? (
                    <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
                      {currentPreset.fields.map((field) => (
                        <div key={field.name} className="space-y-1">
                          <Label className="text-xs">
                            {field.label}
                            {field.required && (
                              <span className="ml-0.5 text-destructive">*</span>
                            )}
                          </Label>
                          <Input
                            type={field.secret ? "password" : "text"}
                            required={field.required}
                            value={formParams[field.name] ?? ""}
                            placeholder={field.placeholder}
                            onChange={(e) =>
                              setFormParams((prev) => ({
                                ...prev,
                                [field.name]: e.target.value,
                              }))
                            }
                          />
                        </div>
                      ))}
                    </div>
                  ) : selectedType === "local" ? (
                    <p className="text-xs text-muted-foreground">
                      {t("create.localHint")}
                    </p>
                  ) : (
                    <div className="space-y-2">
                      <p className="text-xs text-muted-foreground">
                        {t("create.customParamsHint")}
                      </p>
                      {customParamPairs.map((pair, idx) => (
                        <div key={idx} className="flex items-center gap-2">
                          <Input
                            placeholder="key"
                            value={pair.key}
                            onChange={(e) =>
                              setCustomParamPairs((prev) =>
                                prev.map((item, i) =>
                                  i === idx
                                    ? { ...item, key: e.target.value }
                                    : item,
                                ),
                              )
                            }
                          />
                          <Input
                            placeholder="value"
                            value={pair.value}
                            onChange={(e) =>
                              setCustomParamPairs((prev) =>
                                prev.map((item, i) =>
                                  i === idx
                                    ? { ...item, value: e.target.value }
                                    : item,
                                ),
                              )
                            }
                          />
                          <Button
                            type="button"
                            size="icon"
                            variant="ghost"
                            onClick={() =>
                              setCustomParamPairs((prev) =>
                                prev.filter((_, i) => i !== idx),
                              )
                            }
                          >
                            <Trash2 className="h-4 w-4" />
                          </Button>
                        </div>
                      ))}
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        onClick={() =>
                          setCustomParamPairs((prev) => [
                            ...prev,
                            { key: "", value: "" },
                          ])
                        }
                      >
                        <Plus className="mr-1 h-3.5 w-3.5" />
                        {t("create.addParam")}
                      </Button>
                    </div>
                  )}
                </div>
              )}

              <div className="flex justify-end gap-2 pt-2">
                <Button
                  type="button"
                  variant="outline"
                  onClick={() => setView("list")}
                >
                  {tCommon("cancel")}
                </Button>
                <Button type="submit" disabled={savingRemote || submittingAuth}>
                  {(savingRemote || submittingAuth) && (
                    <Loader2 className="mr-1.5 h-4 w-4 animate-spin" />
                  )}
                  {selectedProviderIsOAuth
                    ? t("create.saveAndAuthorize")
                    : tCommon("save")}
                </Button>
              </div>
            </form>
          )}

          {/* 视图 3：OAuth 在线登录 / 重新登录向导 */}
          {view === "auth" && (
            <div className="space-y-4 py-1">
              <div className="flex items-center justify-between">
                <div className="flex items-center gap-2">
                  <Button
                    type="button"
                    variant="ghost"
                    size="sm"
                    className="h-8 gap-1 px-2"
                    onClick={() => {
                      void cancelActiveAuthIfNeeded();
                      setView("list");
                    }}
                  >
                    <ArrowLeft className="h-4 w-4" />
                    {tCommon("back")}
                  </Button>
                  <h3 className="text-sm font-semibold">
                    {t("auth.title", {
                      name: authSession?.remoteName ?? "",
                      type: providerLabel(authSession?.type ?? ""),
                    })}
                  </h3>
                </div>
              </div>

              {(!authSession || authSession.status === "starting") && (
                <div className="flex h-40 flex-col items-center justify-center gap-2 text-sm text-muted-foreground">
                  <Loader2 className="h-5 w-5 animate-spin" />
                  <p>{t("auth.starting")}</p>
                </div>
              )}

              {authSession?.status === "waiting_auth" && (
                <div className="space-y-4">
                  {/* 步骤 1：打开第三方网盘授权页 */}
                  <div className="space-y-2.5 rounded-md border p-3.5">
                    <div className="flex items-center gap-2 text-sm font-medium">
                      <span className="flex h-5 w-5 items-center justify-center rounded-full bg-primary text-xs text-primary-foreground">
                        1
                      </span>
                      {t("auth.step1Title")}
                    </div>
                    <p className="text-xs text-muted-foreground">
                      {t("auth.step1Hint")}
                    </p>
                    <div className="flex flex-wrap gap-2">
                      {authSession.authUrl && (
                        <Button
                          type="button"
                          size="sm"
                          className="gap-1.5"
                          onClick={() =>
                            window.open(
                              authSession.authUrl,
                              "_blank",
                              "noopener,noreferrer",
                            )
                          }
                        >
                          <ExternalLink className="h-3.5 w-3.5" />
                          {t("auth.openAuthPage")}
                        </Button>
                      )}
                      {authSession.authUrl && (
                        <Button
                          type="button"
                          size="sm"
                          variant="outline"
                          className="gap-1.5"
                          onClick={() =>
                            void copyToClipboard(authSession.authUrl ?? "")
                          }
                        >
                          <Copy className="h-3.5 w-3.5" />
                          {t("auth.copyAuthUrl")}
                        </Button>
                      )}
                    </div>
                    {authSession.authUrl && (
                      <Input
                        readOnly
                        value={authSession.authUrl}
                        onClick={(e) => e.currentTarget.select()}
                        onFocus={(e) => e.currentTarget.select()}
                        className="h-8 font-mono text-xs text-muted-foreground"
                        aria-label={t("auth.copyAuthUrl")}
                      />
                    )}
                  </div>

                  {/* 步骤 2：远程服务器 / Docker 回调链接回填 */}
                  <div className="space-y-2.5 rounded-md border p-3.5">
                    <div className="flex items-center gap-2 text-sm font-medium">
                      <span className="flex h-5 w-5 items-center justify-center rounded-full bg-primary text-xs text-primary-foreground">
                        2
                      </span>
                      {t("auth.step2Title")}
                    </div>
                    <p className="text-xs text-muted-foreground">
                      {t("auth.step2Hint", {
                        prefix:
                          authSession.callbackPrefix ??
                          "http://127.0.0.1:53682/",
                      })}
                    </p>
                    <div className="flex gap-2">
                      <Input
                        value={callbackInput}
                        placeholder="http://127.0.0.1:53682/?code=...&state=..."
                        onChange={(e) => setCallbackInput(e.target.value)}
                        disabled={submittingAuth}
                      />
                      <Button
                        type="button"
                        size="sm"
                        disabled={submittingAuth || !callbackInput.trim()}
                        onClick={() => void handleSubmitCallback()}
                      >
                        {submittingAuth && (
                          <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                        )}
                        {t("auth.submitCallback")}
                      </Button>
                    </div>
                    <p className="flex items-center gap-1.5 text-[11px] text-muted-foreground">
                      <Loader2 className="h-3 w-3 animate-spin" />
                      {t("auth.autoListening")}
                    </p>
                  </div>

                  {/* 备选方案：粘贴 rclone authorize Token JSON */}
                  <div className="rounded-md border p-3">
                    <button
                      type="button"
                      className="flex items-center gap-1.5 text-xs font-medium text-muted-foreground hover:text-foreground"
                      onClick={() => setShowManualToken((prev) => !prev)}
                    >
                      <KeyRound className="h-3.5 w-3.5" />
                      {showManualToken
                        ? t("auth.hideManualToken")
                        : t("auth.showManualToken")}
                    </button>
                    {showManualToken && (
                      <div className="mt-3 space-y-2.5">
                        {authSession.commandHint && (
                          <div className="flex items-center justify-between gap-2 rounded bg-muted px-2.5 py-1.5 font-mono text-xs">
                            <span className="truncate">
                              {authSession.commandHint}
                            </span>
                            <Button
                              type="button"
                              size="sm"
                              variant="ghost"
                              className="h-6 px-2"
                              onClick={() =>
                                void copyToClipboard(
                                  authSession.commandHint ?? "",
                                )
                              }
                            >
                              <Copy className="h-3 w-3" />
                            </Button>
                          </div>
                        )}
                        <Textarea
                          rows={4}
                          value={tokenInput}
                          placeholder='{"access_token":"...","token_type":"Bearer","refresh_token":"...","expiry":"..."}'
                          onChange={(e) => setTokenInput(e.target.value)}
                        />
                        <div className="flex justify-end">
                          <Button
                            type="button"
                            size="sm"
                            disabled={submittingAuth || !tokenInput.trim()}
                            onClick={() => void handleSubmitManualToken()}
                          >
                            {submittingAuth && (
                              <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                            )}
                            {t("auth.submitToken")}
                          </Button>
                        </div>
                      </div>
                    )}
                  </div>
                </div>
              )}

              {/* 网盘后置配置问答（如 OneDrive 选 Drive / Google Drive 选 Team Drive） */}
              {authSession?.status === "needs_input" && authSession.question && (
                <div className="space-y-3 rounded-md border p-4">
                  <p className="text-sm font-semibold">
                    {t("auth.additionalSetup")}
                  </p>
                  {authSession.stepError && (
                    <p className="rounded bg-destructive/10 p-2 text-xs text-destructive">
                      {authSession.stepError}
                    </p>
                  )}
                  {authSession.question.Help && (
                    <p className="whitespace-pre-wrap text-xs text-muted-foreground">
                      {authSession.question.Help}
                    </p>
                  )}

                  {authSession.question.Examples &&
                  authSession.question.Examples.length > 0 ? (
                    <RadioGroup
                      value={questionAnswer}
                      onValueChange={setQuestionAnswer}
                      className="space-y-2"
                    >
                      {authSession.question.Examples.map((example) => (
                        <label
                          key={example.Value}
                          className="flex cursor-pointer items-start gap-2.5 rounded-md border p-2.5 text-xs hover:bg-accent"
                        >
                          <RadioGroupItem
                            value={example.Value}
                            className="mt-0.5"
                          />
                          <div className="min-w-0 flex-1">
                            <p className="font-medium">
                              {example.Help || example.Value}
                            </p>
                            {example.Help && (
                              <p className="truncate font-mono text-[11px] text-muted-foreground">
                                {example.Value}
                              </p>
                            )}
                          </div>
                        </label>
                      ))}
                    </RadioGroup>
                  ) : authSession.question.Type === "bool" ? (
                    <RadioGroup
                      value={questionAnswer || "false"}
                      onValueChange={setQuestionAnswer}
                      className="flex gap-4"
                    >
                      <label className="flex items-center gap-2 text-sm">
                        <RadioGroupItem value="false" />
                        {t("auth.boolNo")}
                      </label>
                      <label className="flex items-center gap-2 text-sm">
                        <RadioGroupItem value="true" />
                        {t("auth.boolYes")}
                      </label>
                    </RadioGroup>
                  ) : (
                    <Input
                      type={
                        authSession.question.IsPassword ? "password" : "text"
                      }
                      value={questionAnswer}
                      placeholder={authSession.question.DefaultStr ?? ""}
                      onChange={(e) => setQuestionAnswer(e.target.value)}
                    />
                  )}

                  <div className="flex justify-end gap-2 pt-1">
                    <Button
                      type="button"
                      size="sm"
                      disabled={submittingAuth}
                      onClick={() => void handleContinueQuestion()}
                    >
                      {submittingAuth && (
                        <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                      )}
                      {t("auth.continueStep")}
                    </Button>
                  </div>
                </div>
              )}

              {/* 登录成功 */}
              {authSession?.status === "completed" && (
                <div className="flex flex-col items-center gap-3 rounded-md border border-emerald-500/30 bg-emerald-500/10 p-6 text-center">
                  <CheckCircle2 className="h-10 w-10 text-emerald-600 dark:text-emerald-400" />
                  <p className="text-sm font-semibold">
                    {t("auth.loginSuccess", { name: authSession.remoteName })}
                  </p>
                  <div className="flex flex-wrap justify-center gap-2 pt-1">
                    {onSelectRemote && (
                      <Button
                        type="button"
                        size="sm"
                        className="gap-1.5"
                        onClick={() => {
                          onSelectRemote(authSession.remoteName, true);
                          onOpenChange(false);
                        }}
                      >
                        <FolderOpen className="h-3.5 w-3.5" />
                        {t("auth.useAndChooseDir")}
                      </Button>
                    )}
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      onClick={() => setView("list")}
                    >
                      {t("auth.backToList")}
                    </Button>
                  </div>
                </div>
              )}

              {/* 登录失败 */}
              {authSession?.status === "failed" && (
                <div className="space-y-3 rounded-md border border-destructive/30 bg-destructive/10 p-4 text-sm">
                  <div className="flex items-start gap-2 text-destructive">
                    <AlertCircle className="mt-0.5 h-4 w-4 shrink-0" />
                    <div className="space-y-1">
                      <p className="font-medium">{t("auth.failedTitle")}</p>
                      <p className="break-all text-xs opacity-90">
                        {authSession.error}
                      </p>
                    </div>
                  </div>
                  <div className="flex gap-2">
                    <Button
                      type="button"
                      size="sm"
                      onClick={() =>
                        void beginOAuthLogin(
                          authSession.remoteName,
                          authSession.type,
                        )
                      }
                    >
                      {t("actions.retry")}
                    </Button>
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      onClick={() => setView("list")}
                    >
                      {t("auth.backToList")}
                    </Button>
                  </div>
                </div>
              )}
            </div>
          )}

          {/* 视图 4：导入 rclone.conf */}
          {view === "import" && (
            <div className="space-y-3 py-1">
              <div className="flex items-center gap-2">
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  className="h-8 gap-1 px-2"
                  onClick={() => setView("list")}
                >
                  <ArrowLeft className="h-4 w-4" />
                  {tCommon("back")}
                </Button>
                <h3 className="text-sm font-semibold">{t("import.title")}</h3>
              </div>
              <p className="text-xs text-muted-foreground">
                {t("import.hint")}
              </p>
              <Textarea
                rows={10}
                className="font-mono text-xs"
                value={importContent}
                placeholder={`[gdrive]\ntype = drive\nscope = drive\ntoken = {"access_token":"..."}`}
                onChange={(e) => setImportContent(e.target.value)}
              />
              <label className="flex items-center gap-2 text-xs">
                <Checkbox
                  checked={importReplace}
                  onCheckedChange={(checked) => setImportReplace(Boolean(checked))}
                />
                {t("import.replaceExisting")}
              </label>
              <div className="flex justify-end gap-2">
                <Button
                  type="button"
                  variant="outline"
                  onClick={() => setView("list")}
                >
                  {tCommon("cancel")}
                </Button>
                <Button
                  type="button"
                  disabled={importing || !importContent.trim()}
                  onClick={() => void handleImportConfig()}
                >
                  {importing && (
                    <Loader2 className="mr-1.5 h-4 w-4 animate-spin" />
                  )}
                  {t("import.confirm")}
                </Button>
              </div>
            </div>
          )}
        </div>
      </DialogContent>
    </Dialog>
  );
}
