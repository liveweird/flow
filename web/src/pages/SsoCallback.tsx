import { useEffect, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { Link as RouterLink, parsePath, useLocation, useNavigate } from "react-router-dom";
import { Anchor, Stack } from "@mantine/core";
import { ApiError } from "../api/http";
import { exchangeSsoCode, SessionChangedError, ssoReturnLocation } from "../api/auth";
import AuthCard from "../components/AuthCard";
import LoadingBlock from "../components/LoadingBlock";
import FormErrorAlert from "../components/FormErrorAlert";
import { saveErrorMessage } from "../utils/saveError";

/** Consumes the fragment hand-off exactly once, including under React StrictMode. */
export default function SsoCallback() {
  const { t } = useTranslation();
  const location = useLocation();
  const navigate = useNavigate();
  const [code] = useState(() => new URLSearchParams(location.hash.slice(1)).get("code") ?? "");
  const [error, setError] = useState<string | null>(null);
  const started = useRef(false);
  const mounted = useRef(false);

  useEffect(() => {
    mounted.current = true;
    if (!started.current) {
      started.current = true;
      // Remove the credential-shaped hand-off before the network round trip finishes, so it
      // cannot remain in history, screenshots, copied URLs or referrers.
      const returnTo = ssoReturnLocation(false);
      // SessionBoundary remounts this route when credentials publish. The guard can still
      // reach the validated destination using router state after the fragment is scrubbed.
      navigate({ pathname: location.pathname }, { replace: true, state: { from: parsePath(returnTo) } });
      if (code) {
        exchangeSsoCode(code).then(
          () => {
            ssoReturnLocation(true);
            if (mounted.current) navigate(returnTo, { replace: true });
          },
          (err: unknown) => {
            if (!mounted.current) return;
            if (err instanceof SessionChangedError) {
              navigate("/login", { replace: true });
              return;
            }
            setError(
              err instanceof ApiError && err.status === 401
                ? t("auth.ssoLinkInvalid")
                : err instanceof ApiError && err.status === 429
                  ? t("auth.ssoExchangeThrottled")
                  : saveErrorMessage(err, t, { failed: "auth.ssoCallbackFailed" }),
            );
          },
        );
      }
    }
    return () => { mounted.current = false; };
  }, [code, location.pathname, navigate, t]);

  const failure = error ?? (code ? null : t("auth.ssoLinkInvalid"));
  return (
    <AuthCard title={t("auth.ssoCallbackTitle")}>
      {failure ? (
        <Stack>
          <FormErrorAlert>{failure}</FormErrorAlert>
          <Anchor component={RouterLink} to="/login" size="sm" ta="center">
            {t("auth.backToSignIn")}
          </Anchor>
        </Stack>
      ) : (
        <LoadingBlock />
      )}
    </AuthCard>
  );
}
