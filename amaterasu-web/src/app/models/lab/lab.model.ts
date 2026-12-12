import { LabStatus } from "../../enums/lab-status.enum";
import { LabType } from "../../enums/lab-type.enum";
import { SimpleFormData, ObservableMap, FucntionMap, DropDownQuestion, RadioQuestion, TextQuestion, NumberQuestion, UploadBoxQuestion, CheckBoxQuestion, ButtonQuestion } from "../simple-form-data.model";
import { StoredObject } from "../stored-object.model";

export class Lab extends StoredObject {
  name?: string;
  description?: string;
  status?: LabStatus;
  version?: string;
  capacity?: number;
  labType?: LabType
  dockerFile?: string;
  ready?: boolean;
  vmIds?: number[];
  /** Drafts are only listed for authors and cannot be started. */
  published?: boolean;
  /** A running copy pauses this long after it starts or resumes; unset runs until someone pauses it. */
  copyLifetimeMinutes?: number | null;
  /** A copy nobody works in pauses after this long; unset never. */
  idlePauseMinutes?: number | null;
  /** What Extend adds; unset offers no Extend. */
  extendMinutes?: number | null;
  /** Extends per run, reset when a copy starts fresh. */
  maxExtensions?: number | null;
  /** On a shared copy, players may open the VMs' consoles too; off keeps them to staff. */
  sharedConsolesForPlayers?: boolean;

  constructor(serverResult?: any) {
    if (serverResult) {
      super(serverResult);

      this.name = serverResult.name;
      this.description = serverResult.description;
      this.status = serverResult.status;
      this.version = serverResult.version;
      this.capacity = serverResult.capacity;
      this.labType = serverResult.labType;
      this.dockerFile = serverResult.dockerFile;
      this.ready = serverResult.ready;
      this.vmIds = serverResult.vmIds;
      this.published = serverResult.published;
      this.copyLifetimeMinutes = serverResult.copyLifetimeMinutes ?? null;
      this.idlePauseMinutes = serverResult.idlePauseMinutes ?? null;
      this.extendMinutes = serverResult.extendMinutes ?? null;
      this.maxExtensions = serverResult.maxExtensions ?? null;
      this.sharedConsolesForPlayers = serverResult.sharedConsolesForPlayers === true;
    }
  }
}

export class LabDTO {
  name?: string;
  description?: string;
  version?: string;
  capacity?: number;
  labType?: LabType
  dockerFile?: any;
  createdBy?: string;
  vms?: string[];
  remoteServer?: string;

  constructor(serverResult?: any) {
    if (serverResult) {

      this.name = serverResult.name;
      this.description = serverResult.description;
      this.version = serverResult.version;
      this.capacity = serverResult.capacity;
      this.labType = serverResult.labType;
      this.dockerFile = serverResult.dockerFile ? serverResult.dockerFile.content : undefined;
      this.createdBy = serverResult.createdBy;
      this.vms = serverResult.vms ? serverResult.vms : undefined;
      this.remoteServer = serverResult.remoteServer ? serverResult.remoteServer : undefined;
    }
  }
}


export class LabFormData extends SimpleFormData {
  constructor(
    updateResultsCB: Function = (k: any, v: any) => { },
    observables?: ObservableMap,
    functions?: FucntionMap
  ) {
    super('lab');

    this.preFilledData = new Map<string, string>([
    ]);

    this.questions.push(
      new DropDownQuestion({
        label: "Remote Server",
        key: "remoteServer",
        options: [],
        asyncData: observables && observables['remoteServer'] ? observables['remoteServer'] : undefined,
        neededEnum: { key: 'labType', value: Object.values(LabType) },
      }),
      new RadioQuestion({
        label: 'Lab Type',
        key: 'labType',
        options: Object.values(LabType).filter(e => e !== LabType.UNKNOWN).map(value => ({ key: value, value: value, disabled: false })),
        neededEnum: { key: 'labType', value: Object.values(LabType) },
      }),
      new TextQuestion({
        label: 'Name',
        key: 'name',
        neededEnum: { key: 'labType', value: Object.values(LabType) },
      }),
      new TextQuestion({
        label: 'Description',
        key: 'description',
        neededEnum: { key: 'labType', value: Object.values(LabType) },
      }),
      new TextQuestion({
        label: "Version",
        key: "version",
        neededEnum: { key: 'labType', value: Object.values(LabType) },
      }),
      new NumberQuestion({
        label: "Capacity",
        key: "capacity",
        neededEnum: { key: 'labType', value: Object.values(LabType) },
      }),
      new UploadBoxQuestion({
        label: "DockerCompose",
        key: "dockerFile",
        neededEnum: { key: 'labType', value: [LabType.DOCKER_COMPOSE] },
      }, true),
      new CheckBoxQuestion({
        label: "VMs",
        key: "vms",
        options2: [],
        neededEnum: { key: 'labType', value: [LabType.VIRTUAL_MACHINE] },
        asyncData: observables && observables['vms'] ? observables['vms'] : undefined,
        function: functions && functions['vms'] ? functions['vms'] : undefined
      }, true),
      new ButtonQuestion({
        label: "Validate",
        key: "validate",
        dataBoolean: false,
        neededEnum: { key: 'labType', value: [LabType.DOCKER_COMPOSE] },
        action: (func: () => void) => {
          if (!func) return;
          func();
        }
      }),
    );
    this.questions.forEach((e) => (e.cb = updateResultsCB));
  }
}
