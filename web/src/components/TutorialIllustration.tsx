import { useId } from "react";
import {
  IconArrowRight,
  IconCalendarCheck,
  IconCalendarPlus,
  IconChartBar,
  IconCircleCheck,
  IconClockHour4,
  IconDatabase,
  IconGitMerge,
  IconRefresh,
  IconTag,
} from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import type { TutorialIllustrationKind } from "../utils/tutorials";
import classes from "./Tutorial.module.css";

const diagrams = {
  homeWindows: [
    [IconCalendarPlus, "tutorials.figures.homeWindows.first"],
    [IconCalendarCheck, "tutorials.figures.homeWindows.second"],
  ],
  sprintScope: [
    [IconCalendarPlus, "tutorials.figures.sprintScope.first"],
    [IconRefresh, "tutorials.figures.sprintScope.second"],
    [IconCircleCheck, "tutorials.figures.sprintScope.third"],
  ],
  workItemFlow: [
    [IconClockHour4, "tutorials.figures.workItemFlow.first"],
    [IconClockHour4, "tutorials.figures.workItemFlow.second"],
    [IconClockHour4, "tutorials.figures.workItemFlow.third"],
  ],
  issueLink: [
    [IconTag, "tutorials.figures.issueLink.first"],
    [IconGitMerge, "tutorials.figures.issueLink.second"],
    [IconChartBar, "tutorials.figures.issueLink.third"],
  ],
  effortMeasures: [
    [IconCalendarPlus, "tutorials.figures.effortMeasures.first"],
    [IconCircleCheck, "tutorials.figures.effortMeasures.second"],
    [IconClockHour4, "tutorials.figures.effortMeasures.third"],
  ],
  syncPipeline: [
    [IconDatabase, "tutorials.figures.syncPipeline.first"],
    [IconRefresh, "tutorials.figures.syncPipeline.second"],
    [IconChartBar, "tutorials.figures.syncPipeline.third"],
  ],
} as const;

export default function TutorialIllustration({ kind }: { kind: TutorialIllustrationKind }) {
  const { t } = useTranslation();
  const caption = useId();
  const key = `tutorials.figures.${kind}` as const;
  return (
    <figure className={classes.figure} aria-labelledby={caption}>
      <figcaption className={classes.caption} id={caption}>{t(`${key}.caption`)}</figcaption>
      {kind === "rollingWindows" ? (
        <div className={classes.windows}>
          <div className={classes.firstWindow}>{t("tutorials.figures.rollingWindows.first")}</div>
          <div className={classes.secondWindow}>{t("tutorials.figures.rollingWindows.second")}</div>
          <span className={classes.windowOffset}>{t("tutorials.figures.rollingWindows.offset")}</span>
        </div>
      ) : (
        <ol className={classes.nodes} data-diagram={kind} role="list">
          {diagrams[kind].map(([Icon, label]) => (
            <li key={label} className={classes.node}>
              <Icon size={18} stroke={1.5} aria-hidden />
              <span>{t(label)}</span>
              <IconArrowRight size={14} className={classes.arrow} aria-hidden />
            </li>
          ))}
        </ol>
      )}
    </figure>
  );
}
