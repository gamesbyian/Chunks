import tempfile
import unittest
from pathlib import Path

from tools.check_credentialed_action_pins import unpinned

ROOT = Path(__file__).resolve().parent.parent
PIN = "actions/checkout@" + "a" * 40


class CredentialedActionPinsTest(unittest.TestCase):
    def check(self, workflow, action=None):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            (root / ".github/workflows").mkdir(parents=True)
            (root / ".github/workflows/one.yml").write_text(workflow)
            if action:
                (root / ".github/actions/local").mkdir(parents=True)
                (root / ".github/actions/local/action.yml").write_text(action)
            return unpinned(root)

    def test_this_repository(self):
        self.assertEqual({}, unpinned(ROOT))

    def test_each_kind_of_credential_requires_exact_commits(self):
        for credential in ("env:\n  A: ${{ secrets.a }}\n", "env:\n  A: ${{ format('{0}', secrets['a']) }}\n",
                           "    secrets: inherit\n", "permissions:\n  contents: write\n", "permissions:\n  id-token: write\n",
                           "permissions:\n  deployments: write\n", "permissions: {contents: write}\n", "permissions: write-all\n"):
            with self.subTest(credential):
                for movable in ("actions/checkout@v4", "actions/checkout@main", "actions/checkout@" + "a" * 39):
                    self.assertIn(".github/workflows/one.yml", self.check(credential + f"      - uses: {movable}\n"))
                self.assertEqual({}, self.check(credential + f"      - uses: {PIN} # v4.4.0\n"))

    def test_a_workflow_without_credentials_may_use_tags(self):
        self.assertEqual({}, self.check("permissions:\n  contents: read\n# ${{ secrets.a }}\n      - uses: actions/checkout@v4\n"))

    def test_local_actions_are_followed(self):
        workflow = "env:\n  A: ${{ secrets.a }}\n      - uses: ./.github/actions/local\n"
        self.assertEqual({".github/actions/local/action.yml": ["x/y@v1"]}, self.check(workflow, "    - uses: x/y@v1\n"))
        self.assertEqual({}, self.check(workflow, f"    - uses: {PIN}\n"))


if __name__ == "__main__":
    unittest.main()
