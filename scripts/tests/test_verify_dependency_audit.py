import copy
import unittest

from scripts.verify_dependency_audit import inventory, shared_version_errors, verify


def graph(version="2.0", requested="1.0", direct=False):
    root = "project :example"
    module = "example:library"
    return {
        "root": root,
        "components": [{"id": f"{module}:{version}", "module": module, "version": version}],
        "edges": [{
            "from": root if direct else "example:parent:1.0",
            "requested": f"{module}:{requested}",
            "module": module,
            "version": requested,
            "constraint": False,
            "selected": f"{module}:{version}",
            "selectedModule": module,
            "selectedVersion": version,
            "failure": None,
        }],
    }


def report():
    return {
        "declarations": {":example:implementation": ["module example:parent:1.0"]},
        "classpaths": {
            ":example:debugCompileClasspath": graph(),
            ":example:debugRuntimeClasspath": graph(),
        },
    }


class DependencyAuditTest(unittest.TestCase):
    def test_records_overridden_version_requests_by_classpath(self):
        actual = inventory(report())
        self.assertEqual(len(actual["classpaths"]), 2)
        self.assertEqual(actual["resolved"], [{
            "classpaths": actual["classpaths"],
            "entries": ["example:library:2.0"],
        }])
        self.assertEqual(actual["version_selections"][0]["entries"], [
            "example:library:1.0 -> example:library:2.0",
        ])

    def test_rejects_unresolved_dependency(self):
        value = report()
        edge = value["classpaths"][":example:debugCompileClasspath"]["edges"][0]
        edge["selected"] = None
        edge["failure"] = "Could not find example:library:1.0"
        with self.assertRaisesRegex(ValueError, "Could not find example:library"):
            inventory(value)

    def test_rejects_compile_runtime_disagreement(self):
        value = report()
        value["classpaths"][":example:debugRuntimeClasspath"] = graph(version="3.0")
        with self.assertRaisesRegex(ValueError, "example:library selects 2.0 / 3.0"):
            inventory(value)

    def test_rejects_overridden_direct_pin(self):
        value = report()
        value["classpaths"][":example:debugRuntimeClasspath"] = graph(direct=True)
        with self.assertRaisesRegex(ValueError, "direct request example:library:1.0"):
            inventory(value)

    def test_checks_shared_runtime_versions_and_presence(self):
        module = "example:library"
        versions = {"app": {module: "2.0"}, "remote": {module: "1.0"}}
        self.assertEqual(shared_version_errors(versions, "app", ("remote",), (module,)), [
            "remote / app: example:library selects 1.0 / 2.0",
        ])
        self.assertEqual(shared_version_errors(versions, "app", ("missing",), (module,)), [
            "missing / app: example:library selects None / 2.0",
        ])
        self.assertEqual(shared_version_errors(versions, "app", ("app",), (module,)), [])

    def test_review_detects_removed_declaration_even_if_transitive_graph_is_same(self):
        value = report()
        approved = inventory(value)
        value["declarations"].clear()
        with self.assertRaisesRegex(ValueError, "Dependency inventory changed"):
            verify(inventory(value), approved)

    def test_review_detects_changed_version_request_even_if_selection_is_same(self):
        value = report()
        approved = inventory(value)
        value["classpaths"][":example:debugRuntimeClasspath"] = graph(requested="1.1")
        with self.assertRaisesRegex(ValueError, "Dependency inventory changed"):
            verify(inventory(value), approved)

    def test_review_detects_removed_classpath(self):
        value = report()
        test_classpath = ":example:debugUnitTestRuntimeClasspath"
        value["classpaths"][test_classpath] = graph()
        approved = inventory(value)
        del value["classpaths"][test_classpath]
        with self.assertRaisesRegex(ValueError, "Dependency inventory changed"):
            verify(inventory(value), approved)

    def test_review_detects_removed_selected_module(self):
        value = report()
        approved = inventory(value)
        value["classpaths"][":example:debugRuntimeClasspath"]["components"].clear()
        value["classpaths"][":example:debugRuntimeClasspath"]["edges"].clear()
        with self.assertRaisesRegex(ValueError, "Dependency inventory changed"):
            verify(inventory(value), approved)

    def test_compares_equal_inventories(self):
        value = report()
        verify(inventory(value), inventory(copy.deepcopy(value)))


if __name__ == "__main__":
    unittest.main()
