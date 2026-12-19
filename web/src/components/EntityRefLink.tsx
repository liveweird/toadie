import { Anchor } from "@mantine/core";
import { Link as RouterLink } from "react-router-dom";
import { entityViewPath } from "../utils/entityLinks";

/**
 * A link to another entity's page (2.44.0), built from its identity alone — no lookup, so it
 * costs nothing and survives the target being re-created. Always the absolute path from
 * `entityViewPath`; the visible text is the identifier.
 */
export default function EntityRefLink({
  blueprint,
  identifier,
  size = "sm",
}: {
  blueprint: string;
  identifier: string;
  size?: "xs" | "sm";
}) {
  return (
    <Anchor
      component={RouterLink}
      to={entityViewPath(blueprint, identifier)}
      size={size}
      ff="monospace"
      underline="always"
      style={{ overflowWrap: "anywhere" }}
    >
      {identifier}
    </Anchor>
  );
}
