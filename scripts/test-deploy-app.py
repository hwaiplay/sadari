"""운영 설정 보존과 첫 수동 배포에서 CI로 넘어가는 복구 경계 검사."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

OLD = "sha256:" + "a" * 64
NEW = "sha256:" + "b" * 64
SCRIPT = Path(__file__).with_name("deploy-app.sh").resolve()
BASH = os.environ.get("BASH_BIN", "bash")
MOCK = r'''#!/usr/bin/env bash
set -eu
if [[ $1 = inspect ]]; then
  case "$3" in
    *Config.Env*) echo enabled;;
    *HostPort*) echo 8080;;
    *Image*) cat "$STATE/image";;
    *) exit 1;;
  esac
elif [[ $1 = pull ]]; then [[ $MODE != pullfail ]]
elif [[ $1 = image ]]; then echo "$NEW"
elif [[ $1 = run ]]; then [[ $MODE != incompatible ]]
elif [[ $1 = compose ]]; then
  case " $* " in
    *' config '*) [[ $MODE != configfail ]];;
    *' up '*)
      [[ " $* " = *' --no-deps '* && " $* " = *' --no-build '* && " $* " = *' --pull never '* ]] || exit 9
      count=$(cat "$STATE/count"); count=$((count+1)); echo "$count" > "$STATE/count"
      # 첫 수동 배포의 이전 base에는 수집 비밀이 없으므로 복구 override 필수
      if [[ $APP_IMAGE = "$OLD" ]]; then
        [[ " $* " = *'/collector.compose.yml '* ]] || exit 8
      fi
      echo "$APP_IMAGE" > "$STATE/image"
      if [[ $count = 1 && $MODE = upfail ]]; then exit 1; fi
      if [[ $count = 1 && $MODE = interrupted ]]; then kill -TERM "$PPID"; fi
      ;;
    *) exit 1;;
  esac
else exit 1
fi
'''
CURL = r'''#!/usr/bin/env bash
if [[ $MODE = healthfail && $(cat "$STATE/image") = "$NEW" ]]; then echo 503; else echo 200; fi
'''


def write_lf(path, value):
    with path.open("w", encoding="utf-8", newline="\n") as output:
        output.write(value)


def shell_path(path):
    value = path.as_posix()
    return "/" + value[0].lower() + value[2:] if os.name == "nt" else value


class AppDeploymentTests(unittest.TestCase):
    def run_case(self, mode, expected, changed=False):
        with tempfile.TemporaryDirectory(prefix="sadari-deploy-test ") as temporary:
            parent = Path(temporary).resolve()
            root = parent / "sadari"
            root.mkdir()
            secrets = root / "secrets"
            secrets.mkdir(mode=0o700)
            original = {".env": "APP_IMAGE=old-tag\n", "docker-compose.yml": "services: {app: {}}\n",
                        "secrets/app.env": "SECRET_CANARY=must-stay-private\n",
                        "secrets/firebase-service-account.json": '{"fake":"SECRET_CANARY"}\n'}
            for name, value in original.items():
                (root / name).write_text(value)
            (secrets / "infra.env").write_text("FAKE_DB=isolated\n")
            collector = ("AEGIS_COLLECTOR_ENABLED=true\nAEGIS_COLLECTOR_SOURCE=SADARI\n"
                         "AEGIS_COLLECTOR_SERVICE=sadari-api\nAEGIS_COLLECTOR_ENVIRONMENT=prod\n"
                         "AEGIS_COLLECTOR_ENDPOINT=https://collector.example.invalid/api/v1/triage/events\n"
                         "AEGIS_COLLECTOR_WEBHOOK_KEY=" + "d" * 64 + "\n"
                         "AEGIS_COLLECTOR_ALLOWED_ROUTES=/api/items/{id}\n")
            if mode == "disabled":
                collector = collector.replace("ENABLED=true", "ENABLED=false")
            if mode == "wrongsource":
                collector = collector.replace("SOURCE=SADARI", "SOURCE=OTHER")
            if mode == "badkey":
                collector = collector.replace("d" * 64, "SECRET_CANARY")
            if mode == "duplicatekey":
                collector += "AEGIS_COLLECTOR_ENABLED=false\n"
            if mode != "missing":
                (secrets / "aegis-collector.env").write_text(collector)
                (secrets / "aegis-collector.env").chmod(0o600)
            bundle = parent / "bundle"
            bundle.mkdir()
            for name in (".env", "docker-compose.yml", "app.env", "firebase-service-account.json"):
                (bundle / name).write_text("# new-configuration\n")
            (bundle / "docker-compose.yml").write_text("# ./secrets/aegis-collector.env\nservices: {app: {}}\n")
            state = parent / "state"
            state.mkdir()
            (state / "image").write_text(OLD + "\n")
            (state / "count").write_text("0\n")
            binaries = parent / "bin"
            binaries.mkdir()
            for name, body in {"docker": MOCK, "curl": CURL, "sleep": "#!/usr/bin/env bash\nexit 0\n"}.items():
                write_lf(binaries / name, body)
                (binaries / name).chmod(0o755)
            if os.name == "nt":
                write_lf(binaries / "stat",
                    '#!/usr/bin/env bash\n[[ ${@: -1} = secrets ]] && echo 700 || echo 600\n')
                write_lf(binaries / "install",
                    '#!/usr/bin/env bash\nset -eu\nif [[ $1 = -d ]]; then mkdir -p "${@: -1}"; '
                    'else cp "${@: -2:1}" "${@: -1}"; fi\n')
            if mode == "locked":
                (root / ".app-deploy.lock").mkdir()
            environment = dict(os.environ, MOCK_BIN=shell_path(binaries), DOCKER_BIN=shell_path(binaries / "docker"),
                               STATE=shell_path(state), MODE=mode, NEW=NEW, OLD=OLD)
            image = "ghcr.io/example/sadari:" + "e" * 40 if mode == "pullfail" else NEW
            result = subprocess.run([BASH, "-c", 'export PATH="$MOCK_BIN:$PATH"; script=$1; shift; source "$script"',
                                     "test", shell_path(SCRIPT), shell_path(root), shell_path(bundle), image],
                                    env=environment, capture_output=True, text=True, encoding="utf-8", timeout=25)
            self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
            self.assertNotIn("SECRET_CANARY", result.stdout + result.stderr)
            self.assertNotIn("d" * 64, result.stdout + result.stderr)
            self.assertEqual((state / "image").read_text().strip(), NEW if changed else OLD)
            if not changed:
                for name, value in original.items():
                    self.assertEqual((root / name).read_text(), value)
            if mode != "missing":
                self.assertEqual((secrets / "aegis-collector.env").read_text(), collector)
            self.assertEqual((root / ".app-deploy.lock").exists(), mode == "locked")
            return int((state / "count").read_text())

    def test_success(self):
        self.assertEqual(self.run_case("success", 0, changed=True), 1)

    def test_input_and_pull_failure_preserve_files(self):
        for mode in ("missing", "disabled", "wrongsource", "badkey", "duplicatekey", "locked",
                     "pullfail", "incompatible", "configfail"):
            with self.subTest(mode=mode):
                self.assertEqual(self.run_case(mode, 1), 0)

    def test_old_base_configuration_rollback(self):
        for mode in ("upfail", "healthfail"):
            with self.subTest(mode=mode):
                self.assertEqual(self.run_case(mode, 1), 2)

    def test_interruption_rolls_back(self):
        self.assertEqual(self.run_case("interrupted", 143), 2)


if __name__ == "__main__":
    unittest.main()
