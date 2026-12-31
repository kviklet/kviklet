import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, describe, expect, test, vi } from "vitest";
import {
  DatabaseConnectionResponse,
  DatabaseProtocol,
  DatabaseType,
  KubernetesConnectionResponse,
} from "../../../../api/DatasourceApi";
import UpdateDatasourceConnectionForm from "./UpdateDatasourceConnectionForm";
import UpdateKubernetesConnectionForm from "./UpdateKubernetesConnectionForm";

const mockEditConnection = vi.fn();

const datasourceConnection = {
  _type: "DATASOURCE",
  id: "pg-prod",
  displayName: "Postgres Prod",
  type: "POSTGRESQL",
  protocol: "POSTGRESQL",
  maxExecutions: 1,
  authenticationType: "USER_PASSWORD",
  username: "kviklet",
  hostname: "db.internal",
  port: 5432,
  description: "Production database",
  databaseName: null,
  reviewConfig: { numTotalRequired: 1 },
  additionalJDBCOptions: undefined,
  dumpsEnabled: false,
  temporaryAccessEnabled: true,
  explainEnabled: false,
  dryRunEnabled: false,
  dryRunRequiresApproval: true,
  roleArn: null,
  maxTemporaryAccessDuration: null,
  storeResults: false,
  category: "prod",
  permissions: ["datasource_connection:edit"],
} as DatabaseConnectionResponse;

const kubernetesConnection = {
  _type: "KUBERNETES",
  id: "k8s-prod",
  displayName: "Kubernetes Prod",
  description: "Production cluster",
  reviewConfig: { numTotalRequired: 1 },
  maxExecutions: 1,
  temporaryAccessEnabled: true,
  storeResults: false,
  category: null,
  kubernetesExecInitialWaitTimeoutSeconds: 5,
  kubernetesExecTimeoutMinutes: 60,
  permissions: ["datasource_connection:edit"],
} as KubernetesConnectionResponse;

const replaceValue = (element: HTMLElement, value: string) => {
  userEvent.clear(element);
  userEvent.type(element, value);
};

describe("UpdateDatasourceConnectionForm", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  const renderForm = () =>
    render(
      <UpdateDatasourceConnectionForm
        connection={datasourceConnection}
        editConnection={mockEditConnection}
      />,
    );

  test("submits the edited form values", async () => {
    renderForm();

    replaceValue(screen.getByLabelText("Name"), "Postgres Primary");
    fireEvent.click(screen.getByText("Save"));

    await waitFor(() => expect(mockEditConnection).toHaveBeenCalledTimes(1));
    expect(mockEditConnection.mock.calls[0][0]).toEqual({
      connectionType: "DATASOURCE",
      displayName: "Postgres Primary",
      description: "Production database",
      type: "POSTGRESQL",
      protocol: "POSTGRESQL",
      hostname: "db.internal",
      port: 5432,
      username: "kviklet",
      password: "",
      databaseName: "",
      reviewConfig: { numTotalRequired: 1 },
      additionalJDBCOptions: "",
      maxExecutions: 1,
      authenticationType: "USER_PASSWORD",
      dumpsEnabled: false,
      temporaryAccessEnabled: true,
      explainEnabled: false,
      dryRunEnabled: false,
      dryRunRequiresApproval: true,
      maxTemporaryAccessDuration: null,
      roleArn: null,
      storeResults: false,
      category: "prod",
    });
  });

  test("hides Dumps Enabled for Postgres connections", () => {
    renderForm();
    expect(screen.queryByLabelText("Dumps Enabled")).not.toBeInTheDocument();
  });

  test("hides Dumps Enabled for MongoDB connections", () => {
    render(
      <UpdateDatasourceConnectionForm
        connection={{
          ...datasourceConnection,
          type: DatabaseType.MONGODB,
          protocol: DatabaseProtocol.MONGODB,
        }}
        editConnection={mockEditConnection}
      />,
    );
    expect(screen.queryByLabelText("Dumps Enabled")).not.toBeInTheDocument();
  });

  test("hides Dumps Enabled for MariaDB with AWS IAM authentication", () => {
    render(
      <UpdateDatasourceConnectionForm
        connection={{
          ...datasourceConnection,
          type: DatabaseType.MARIADB,
          protocol: DatabaseProtocol.MARIADB,
          authenticationType:
            "AWS_IAM" as DatabaseConnectionResponse["authenticationType"],
          dumpsEnabled: false,
        }}
        editConnection={mockEditConnection}
      />,
    );
    expect(screen.queryByLabelText("Dumps Enabled")).not.toBeInTheDocument();
  });

  test("resets legacy dumpsEnabled to false when saving an unsupported connection", async () => {
    render(
      <UpdateDatasourceConnectionForm
        connection={{
          ...datasourceConnection,
          type: DatabaseType.POSTGRES,
          protocol: DatabaseProtocol.POSTGRESQL,
          dumpsEnabled: true,
        }}
        editConnection={mockEditConnection}
      />,
    );

    expect(screen.queryByLabelText("Dumps Enabled")).not.toBeInTheDocument();
    replaceValue(screen.getByLabelText("Name"), "Postgres Updated");
    fireEvent.click(screen.getByText("Save"));

    await waitFor(() => expect(mockEditConnection).toHaveBeenCalledTimes(1));
    expect(mockEditConnection.mock.calls[0][0]).toMatchObject({
      type: "POSTGRESQL",
      dumpsEnabled: false,
    });
  });

  test("shows Dumps Enabled for MariaDB and clears it when switching to Postgres", async () => {
    const { container } = render(
      <UpdateDatasourceConnectionForm
        connection={{
          ...datasourceConnection,
          type: DatabaseType.MARIADB,
          protocol: DatabaseProtocol.MARIADB,
          dumpsEnabled: false,
        }}
        editConnection={mockEditConnection}
      />,
    );

    const checkbox = screen.getByLabelText("Dumps Enabled");
    expect(checkbox).not.toBeChecked();
    fireEvent.click(checkbox);
    expect(checkbox).toBeChecked();

    const typeSelect = container.querySelector('select[name="type"]')!;
    fireEvent.change(typeSelect, { target: { value: DatabaseType.POSTGRES } });
    await waitFor(() => {
      expect(screen.queryByLabelText("Dumps Enabled")).not.toBeInTheDocument();
    });

    fireEvent.click(screen.getByText("Save"));
    await waitFor(() => expect(mockEditConnection).toHaveBeenCalledTimes(1));
    expect(mockEditConnection.mock.calls[0][0]).toMatchObject({
      type: "POSTGRESQL",
      dumpsEnabled: false,
    });
  });

  test("resets dryRunEnabled to false when switching from Postgres to MongoDB", async () => {
    const { container } = render(
      <UpdateDatasourceConnectionForm
        connection={{
          ...datasourceConnection,
          type: DatabaseType.POSTGRES,
          protocol: DatabaseProtocol.POSTGRESQL,
          dryRunEnabled: true,
        }}
        editConnection={mockEditConnection}
      />,
    );

    expect(screen.getByLabelText("Enable Dry Run")).toBeChecked();

    const typeSelect = container.querySelector('select[name="type"]')!;
    fireEvent.change(typeSelect, { target: { value: DatabaseType.MONGODB } });
    await waitFor(() => {
      expect(screen.getByLabelText("Enable Dry Run")).toBeDisabled();
      expect(screen.getByLabelText("Enable Dry Run")).not.toBeChecked();
    });

    fireEvent.click(screen.getByText("Save"));
    await waitFor(() => expect(mockEditConnection).toHaveBeenCalledTimes(1));
    expect(mockEditConnection.mock.calls[0][0]).toMatchObject({
      type: "MONGODB",
      dryRunEnabled: false,
    });
  });
});

describe("UpdateKubernetesConnectionForm", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  const renderForm = () =>
    render(
      <UpdateKubernetesConnectionForm
        connection={kubernetesConnection}
        editConnection={mockEditConnection}
      />,
    );

  test("submits the edited form values", async () => {
    renderForm();

    replaceValue(
      screen.getByTestId("kubernetes-connection-name"),
      "Kubernetes Primary",
    );
    fireEvent.click(screen.getByTestId("save-kubernetes-connection-button"));

    await waitFor(() => expect(mockEditConnection).toHaveBeenCalledTimes(1));
    expect(mockEditConnection.mock.calls[0][0]).toEqual({
      connectionType: "KUBERNETES",
      displayName: "Kubernetes Primary",
      description: "Production cluster",
      reviewConfig: { numTotalRequired: 1 },
      maxExecutions: 1,
      storeResults: false,
      kubernetesExecInitialWaitTimeoutSeconds: 5,
      kubernetesExecTimeoutMinutes: 60,
      category: null,
    });
  });
});
