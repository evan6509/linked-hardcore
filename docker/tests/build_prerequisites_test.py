#!/usr/bin/env python3
"""Check dependencies of the executor-backed tests in the Gradle image stage."""
from pathlib import Path
import re
import unittest


class BuildPrerequisitesTest(unittest.TestCase):
    def test_plugin_is_a_build_gate_and_release_uses_tested_jar(self):
        import yaml
        workflow = Path(__file__).resolve().parents[2] / ".github/workflows/build.yml"
        jobs = yaml.safe_load(workflow.read_text())["jobs"]
        plugin = jobs["server-plugin"]
        self.assertNotIn("if", plugin)
        self.assertTrue(any("-p server-plugin" in step.get("run", "") for step in plugin["steps"]))
        self.assertIn("server-plugin", jobs["downloads"]["needs"])
        for name in ("downloads", "release"):
            self.assertIn("refs/heads/main", jobs[name]["if"])
            self.assertIn("github.event_name == 'push'", jobs[name]["if"])
        upload = next(step["with"] for step in plugin["steps"]
                      if step.get("with", {}).get("name") == "linked-hardcore-server")
        self.assertEqual(upload["path"], "server-plugin/build/libs/linked-hardcore-server-${{ env.MOD_VERSION }}.jar")
        self.assertEqual(jobs["release"]["needs"], "downloads")
        self.assertEqual(jobs["build"]["strategy"]["matrix"]["minecraft"], ["26.2", "26.3", "26.4", "26.4.1"])
        self.assertEqual([key for key, job in jobs.items() if job.get("permissions", {}).get("contents") == "write"],
                         ["release"])
        self.assertTrue(any(step.get("with", {}).get("name") == upload["name"]
                            and step["with"]["path"] == "dist"
                            for step in jobs["downloads"]["steps"]))

    def test_reset_executor_dependency_is_installed_before_gradle_tests(self):
        dockerfile = (Path(__file__).resolve().parents[2] / "Dockerfile").read_text()
        instructions = dockerfile.replace("\\\n", " ").splitlines()
        in_build = False
        installed = set()
        for instruction in instructions:
            if instruction.startswith("FROM "):
                in_build = instruction.endswith(" AS build")
            if not in_build or not instruction.startswith("RUN "):
                continue
            for command in instruction[4:].split("&&"):
                if re.search(r"\bapt-get\s+install\b", command):
                    installed.update(command.split())
                if "./gradlew" in command:
                    self.assertIn("jq", installed,
                                  "Gradle tests invoke the reset executor, which requires jq")
                    return
        self.fail("Gradle image build step was not found")


if __name__ == "__main__":
    unittest.main()
