"use client";

import React, { useCallback, useEffect, useState } from "react";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import {
  ChevronRight,
  Folder,
  FolderPlus,
  HardDrive,
  Loader2,
  RefreshCw,
  ArrowUp,
  AlertCircle,
} from "lucide-react";
import {
  browseRcloneDirectories,
  createRcloneDirectory,
  joinRemoteTarget,
  type RcloneDirectoryItem,
} from "@/lib/rclone-api";
import { useTranslations } from "next-intl";
import { useToast } from "@/hooks/use-toast";

type RcloneDirectoryDialogProps = {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  remoteName: string;
  initialPath?: string;
  configPath?: string;
  onSelect: (fullRemotePath: string) => void;
  onReloginRequest?: (remoteName: string) => void;
};

export default function RcloneDirectoryDialog({
  open,
  onOpenChange,
  remoteName,
  initialPath = "",
  configPath,
  onSelect,
  onReloginRequest,
}: RcloneDirectoryDialogProps) {
  const t = useTranslations("rclone");
  const tCommon = useTranslations("common");
  const { toast } = useToast();

  const [currentPath, setCurrentPath] = useState(initialPath);
  const [parentPath, setParentPath] = useState("");
  const [directories, setDirectories] = useState<RcloneDirectoryItem[]>([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const [creatingFolder, setCreatingFolder] = useState(false);
  const [newFolderName, setNewFolderName] = useState("");
  const [submittingFolder, setSubmittingFolder] = useState(false);

  const loadDirectory = useCallback(
    async (targetPath: string) => {
      if (!remoteName) return;
      setLoading(true);
      setError(null);
      try {
        const res = await browseRcloneDirectories({
          remote: remoteName,
          path: targetPath,
          configPath,
        });
        setCurrentPath(res.path);
        setParentPath(res.parentPath ?? "");
        setDirectories(res.directories ?? []);
      } catch (err) {
        const message =
          err instanceof Error ? err.message : t("browse.loadFailed");
        setError(message);
        setDirectories([]);
      } finally {
        setLoading(false);
      }
    },
    [remoteName, configPath, t],
  );

  useEffect(() => {
    if (open && remoteName) {
      setCreatingFolder(false);
      setNewFolderName("");
      void loadDirectory(initialPath);
    }
  }, [open, remoteName, initialPath, loadDirectory]);

  const isAbsolute = currentPath.startsWith("/");
  const breadcrumbs = currentPath
    ? currentPath.split("/").filter(Boolean)
    : [];

  const handleGoUp = () => {
    void loadDirectory(parentPath);
  };

  const handleCreateFolder = async () => {
    const trimmed = newFolderName.trim();
    if (!trimmed) return;
    setSubmittingFolder(true);
    try {
      const created = await createRcloneDirectory({
        remote: remoteName,
        path: currentPath,
        name: trimmed,
        configPath,
      });
      toast({ title: t("browse.folderCreated", { name: created.name }) });
      setNewFolderName("");
      setCreatingFolder(false);
      await loadDirectory(currentPath);
    } catch (err) {
      toast({
        variant: "error",
        title: t("browse.createFailed"),
        description: err instanceof Error ? err.message : undefined,
      });
    } finally {
      setSubmittingFolder(false);
    }
  };

  const fullSelectedTarget = joinRemoteTarget(remoteName, currentPath);

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="flex max-h-[85vh] w-[95vw] max-w-xl flex-col overflow-hidden">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2">
            <Folder className="h-5 w-5" />
            {t("browse.title", { remote: remoteName })}
          </DialogTitle>
          <DialogDescription>{t("browse.description")}</DialogDescription>
        </DialogHeader>

        {/* 工具栏与面包屑 */}
        <div className="flex flex-wrap items-center justify-between gap-2 rounded-md border bg-muted/40 px-3 py-2">
          <div className="flex min-w-0 flex-1 flex-wrap items-center gap-1 text-xs">
            <button
              type="button"
              onClick={() => void loadDirectory("")}
              className="inline-flex items-center gap-1 rounded px-1.5 py-0.5 font-medium hover:bg-accent"
            >
              <HardDrive className="h-3.5 w-3.5" />
              <span>{remoteName}:</span>
            </button>
            {breadcrumbs.map((segment, index) => {
              const joined = breadcrumbs.slice(0, index + 1).join("/");
              const target = isAbsolute ? `/${joined}` : joined;
              return (
                <React.Fragment key={target}>
                  <ChevronRight className="h-3.5 w-3.5 shrink-0 text-muted-foreground" />
                  <button
                    type="button"
                    onClick={() => void loadDirectory(target)}
                    className="max-w-[140px] truncate rounded px-1.5 py-0.5 hover:bg-accent"
                    title={segment}
                  >
                    {segment}
                  </button>
                </React.Fragment>
              );
            })}
          </div>
          <div className="flex shrink-0 items-center gap-1">
            <Button
              type="button"
              variant="ghost"
              size="sm"
              className="h-7 px-2"
              disabled={loading || !currentPath || currentPath === "/"}
              onClick={handleGoUp}
              title={t("browse.parentDir")}
            >
              <ArrowUp className="h-3.5 w-3.5" />
            </Button>
            <Button
              type="button"
              variant="ghost"
              size="sm"
              className="h-7 px-2"
              disabled={loading}
              onClick={() => void loadDirectory(currentPath)}
              title={t("actions.refresh")}
            >
              <RefreshCw
                className={`h-3.5 w-3.5 ${loading ? "animate-spin" : ""}`}
              />
            </Button>
            <Button
              type="button"
              variant="outline"
              size="sm"
              className="h-7 gap-1 px-2 text-xs"
              disabled={loading}
              onClick={() => setCreatingFolder((prev) => !prev)}
            >
              <FolderPlus className="h-3.5 w-3.5" />
              {t("browse.newFolder")}
            </Button>
          </div>
        </div>

        {/* 新建目录输入条 */}
        {creatingFolder && (
          <div className="flex items-center gap-2">
            <Input
              value={newFolderName}
              onChange={(e) => setNewFolderName(e.target.value)}
              placeholder={t("browse.newFolderPlaceholder")}
              onKeyDown={(e) => {
                if (e.key === "Enter") {
                  e.preventDefault();
                  void handleCreateFolder();
                }
              }}
              disabled={submittingFolder}
              autoFocus
            />
            <Button
              type="button"
              size="sm"
              disabled={submittingFolder || !newFolderName.trim()}
              onClick={() => void handleCreateFolder()}
            >
              {submittingFolder && (
                <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" />
              )}
              {tCommon("add")}
            </Button>
            <Button
              type="button"
              size="sm"
              variant="ghost"
              disabled={submittingFolder}
              onClick={() => {
                setCreatingFolder(false);
                setNewFolderName("");
              }}
            >
              {tCommon("cancel")}
            </Button>
          </div>
        )}

        {/* 目录列表主体 */}
        <div className="min-h-[220px] flex-1 overflow-y-auto rounded-md border">
          {loading ? (
            <div className="flex h-[220px] items-center justify-center gap-2 text-sm text-muted-foreground">
              <Loader2 className="h-4 w-4 animate-spin" />
              {tCommon("loading")}
            </div>
          ) : error ? (
            <div className="flex flex-col items-start gap-3 p-4 text-sm">
              <div className="flex items-start gap-2 text-destructive">
                <AlertCircle className="mt-0.5 h-4 w-4 shrink-0" />
                <div className="space-y-1">
                  <p className="font-medium">{t("browse.loadFailed")}</p>
                  <p className="break-all text-xs opacity-90">{error}</p>
                </div>
              </div>
              <div className="flex flex-wrap gap-2">
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  onClick={() => void loadDirectory(currentPath)}
                >
                  {t("actions.retry")}
                </Button>
                {currentPath && (
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    onClick={() => void loadDirectory("")}
                  >
                    {t("browse.backToRoot")}
                  </Button>
                )}
                {onReloginRequest && (
                  <Button
                    type="button"
                    size="sm"
                    onClick={() => {
                      onOpenChange(false);
                      onReloginRequest(remoteName);
                    }}
                  >
                    {t("actions.relogin")}
                  </Button>
                )}
              </div>
            </div>
          ) : directories.length === 0 ? (
            <div className="flex h-[220px] flex-col items-center justify-center gap-1 text-sm text-muted-foreground">
              <Folder className="h-8 w-8 opacity-40" />
              <p>{t("browse.empty")}</p>
              <p className="text-xs">{t("browse.emptyHint")}</p>
            </div>
          ) : (
            <div className="divide-y">
              {directories.map((dir) => (
                <button
                  key={dir.path}
                  type="button"
                  onClick={() => void loadDirectory(dir.path)}
                  className="flex w-full items-center justify-between px-3 py-2.5 text-left text-sm transition-colors hover:bg-accent"
                >
                  <span className="flex min-w-0 items-center gap-2">
                    <Folder className="h-4 w-4 shrink-0 text-amber-500" />
                    <span className="truncate">{dir.name}</span>
                  </span>
                  <ChevronRight className="h-4 w-4 shrink-0 text-muted-foreground" />
                </button>
              ))}
            </div>
          )}
        </div>

        {/* 底部当前选中路径和确认按钮 */}
        <div className="rounded-md bg-muted/50 px-3 py-2 text-xs">
          <span className="text-muted-foreground">{t("browse.selectedTarget")}</span>
          <code className="ml-1 break-all font-mono font-medium">
            {fullSelectedTarget}
          </code>
        </div>

        <DialogFooter className="gap-2">
          <Button
            type="button"
            variant="outline"
            onClick={() => onOpenChange(false)}
          >
            {tCommon("cancel")}
          </Button>
          <Button
            type="button"
            disabled={!remoteName || loading}
            onClick={() => {
              onSelect(fullSelectedTarget);
              onOpenChange(false);
            }}
          >
            {t("browse.selectCurrent")}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
