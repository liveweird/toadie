// The "Open", "Copy link" and "Versions" menu items shared by the Entities list's row menu, the Entity
// hierarchy's row menu and the Entity graph's node context menu (2.44.0). Renders Mantine `Menu`
// items ONLY, so the caller owns the surrounding `Menu` (the `EntityQueryActionItems` idiom).
// Copy link is omitted when the browser has no Clipboard API (`useCopyEntityLink` answers null).

import { Menu } from "@mantine/core";
import { IconExternalLink, IconHistory, IconLink } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import { useCopyEntityLink } from "../hooks/useCopyEntityLink";
import { entityVersionsPath, entityViewPath } from "../utils/entityLinks";

export default function EntityLinkMenuItems({ blueprint, identifier }: { blueprint: string; identifier: string }) {
  const { t } = useTranslation();
  const copyLink = useCopyEntityLink();
  return (
    <>
      <Menu.Item
        component={RouterLink}
        to={entityViewPath(blueprint, identifier)}
        leftSection={<IconExternalLink size={14} />}
      >
        {t("entities.link.open")}
      </Menu.Item>
      {copyLink && (
        <Menu.Item leftSection={<IconLink size={14} />} onClick={() => copyLink(blueprint, identifier)}>
          {t("entities.link.copy")}
        </Menu.Item>
      )}
      <Menu.Item
        component={RouterLink}
        to={entityVersionsPath(blueprint, identifier)}
        leftSection={<IconHistory size={14} />}
      >
        {t("entityVersions.title")}
      </Menu.Item>
    </>
  );
}
