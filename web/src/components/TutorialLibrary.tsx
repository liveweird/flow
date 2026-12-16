import { useId, useLayoutEffect, useRef } from "react";
import { ActionIcon, Button, Group, SimpleGrid, Stack, Title } from "@mantine/core";
import { IconPlayerPlay, IconX } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import type { NavSection } from "../utils/navigation";
import classes from "./Tutorial.module.css";

export default function TutorialLibrary({ sections, onClose, onQuickTour, onSelect }: {
  sections: NavSection[];
  onClose: () => void;
  onQuickTour: () => void;
  onSelect: (leaf: NavSection["items"][number]) => void;
}) {
  const { t } = useTranslation();
  const titleId = useId();
  const dialog = useRef<HTMLDialogElement>(null);
  const quickTour = useRef<HTMLButtonElement>(null);

  useLayoutEffect(() => {
    dialog.current?.showModal();
    quickTour.current?.focus();
  }, []);

  return (
    <dialog ref={dialog} aria-labelledby={titleId} onClose={onClose} className={classes.library}>
      <Stack gap="lg">
        <Group align="center" justify="space-between">
          <Title id={titleId} order={1} size="h3">{t("tutorials.label")}</Title>
          <form method="dialog">
            <ActionIcon type="submit" size="lg" aria-label={t("common.action.close")}>
              <IconX size={18} aria-hidden />
            </ActionIcon>
          </form>
        </Group>
        <Group>
          <Button ref={quickTour} leftSection={<IconPlayerPlay size={16} aria-hidden />} onClick={onQuickTour}>
            {t("tutorials.quickTour")}
          </Button>
        </Group>
        <SimpleGrid cols={{ base: 1, sm: 3 }} spacing="lg">
          {sections.map((section) => (
            <Stack key={section.label} gap={4}>
              <Title order={2} size="sm" mb={4}>{t(section.label)}</Title>
              {section.items.map((leaf) => {
                const Icon = leaf.icon;
                return (
                  <Button
                    key={leaf.to}
                    classNames={{ root: classes.libraryItem, label: classes.libraryItemLabel }}
                    leftSection={<Icon size={16} stroke={1.5} aria-hidden />}
                    variant="subtle"
                    color="gray"
                    size="sm"
                    justify="flex-start"
                    onClick={() => onSelect(leaf)}
                  >
                    {t(leaf.label)}
                  </Button>
                );
              })}
            </Stack>
          ))}
        </SimpleGrid>
      </Stack>
    </dialog>
  );
}
