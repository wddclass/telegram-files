import { useCallback, useState } from "react";
import { toast } from "./use-toast";
import { useTranslations } from "next-intl";

export function useCopyToClipboard(): [string | null, (value: string) => void] {
  const [state, setState] = useState<string | null>(null);

  const t = useTranslations("toast");
  const copyToClipboard = useCallback(
    (value: string) => {
      const notifySuccess = () => {
        setState(value);
        toast({
          variant: "success",
          title: t("copied"),
          description: (
            <p className="line-clamp-1">
              <code className="text-xs">{value}</code>
            </p>
          ),
        });
      };

      const notifyFailure = () => {
        toast({
          variant: "error",
          title: t("copyFailed"),
        });
      };

      // 非 HTTPS（如局域网 NAS/服务器 HTTP）同步走 Dialog 内降级复制，避免丢失用户手势或被 FocusScope 拦截
      if (!window.isSecureContext || !navigator?.clipboard?.writeText) {
        if (oldSchoolCopy(value)) {
          notifySuccess();
        } else {
          notifyFailure();
        }
        return;
      }

      void navigator.clipboard
        .writeText(value)
        .then(() => {
          notifySuccess();
        })
        .catch(() => {
          if (oldSchoolCopy(value)) {
            notifySuccess();
          } else {
            notifyFailure();
          }
        });
    },
    [t],
  );

  return [state, copyToClipboard];
}

function oldSchoolCopy(text: string): boolean {
  const dialogs = document.querySelectorAll<HTMLElement>('[role="dialog"]');
  const mountTarget =
    dialogs.length > 0 ? dialogs[dialogs.length - 1]! : document.body;

  const tempTextArea = document.createElement("textarea");
  tempTextArea.value = text;
  tempTextArea.setAttribute("readonly", "");
  tempTextArea.style.position = "fixed";
  tempTextArea.style.top = "0";
  tempTextArea.style.left = "0";
  tempTextArea.style.opacity = "0";
  tempTextArea.style.pointerEvents = "none";

  mountTarget.appendChild(tempTextArea);
  tempTextArea.focus({ preventScroll: true });
  tempTextArea.select();
  tempTextArea.setSelectionRange(0, text.length);

  let copied = false;
  try {
    copied = document.execCommand("copy");
  } catch {
    copied = false;
  } finally {
    mountTarget.removeChild(tempTextArea);
  }
  return copied;
}
