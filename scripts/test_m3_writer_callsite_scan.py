"""Unit checks for the M3 writer call-site scanner's javap parsing."""

import importlib.util
import sys
import unittest
from pathlib import Path
from types import ModuleType


def _load() -> ModuleType:
    path = Path(__file__).with_name("m3_writer_callsite_scan.py")
    spec = importlib.util.spec_from_file_location(path.stem.replace("-", "_"), path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load {path}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


scan = _load()

JAVAP_SAMPLE = (
    'public class net.minecraft.class_1234 extends java.lang.Object {\n'
    '  public void method_1(net.minecraft.class_2338, net.minecraft.class_2680);\n'
    '    12: invokevirtual #3,  4  // Method net/minecraft/class_1937.method_8652:'
    '(Lnet/minecraft/class_2338;Lnet/minecraft/class_2680;I)Z\n'
    '    20: invokeinterface #5,  4  // InterfaceMethod net/minecraft/class_1945.method_30092:'
    '(Lnet/minecraft/class_2338;Lnet/minecraft/class_2680;II)Z\n'
    '    28: invokevirtual #7  // Method method_29199:(J)V\n'
    '  private void method_2();\n'
    '    3: invokevirtual #9  // Method net/minecraft/class_2818.method_12010:'
    '(Lnet/minecraft/class_2338;Lnet/minecraft/class_2680;Z)Lnet/minecraft/class_2680;\n'
    '    6: invokevirtual #11  // Method net/minecraft/class_2818.method_8888:()V\n'
)
class CallSiteScanParsingTest(unittest.TestCase):
    def test_counts_owned_and_same_class_invocations_with_their_caller(self) -> None:
        counts = scan.parse_javap_output(JAVAP_SAMPLE, scan.TARGET_METHODS)
        self.assertEqual(
            counts[(
                scan.TARGET_METHODS["method_8652"], "class_1937", "method_8652",
                "net.minecraft.class_1234",
                "public void method_1(net.minecraft.class_2338, net.minecraft.class_2680);",
            )],
            1,
        )
        self.assertEqual(
            counts[(
                scan.TARGET_METHODS["method_30092"], "class_1945", "method_30092",
                "net.minecraft.class_1234",
                "public void method_1(net.minecraft.class_2338, net.minecraft.class_2680);",
            )],
            1,
        )
        # Same-class invocation: javap omits the owner, so the caller class supplies it.
        same_class = [key for key in counts if key[2] == "method_29199"]
        self.assertEqual(len(same_class), 1)
        self.assertEqual(same_class[0][1], "class_1234")

    def test_untracked_methods_are_not_counted(self) -> None:
        counts = scan.parse_javap_output(JAVAP_SAMPLE, scan.TARGET_METHODS)
        self.assertFalse(any(key[2] == "method_8888" for key in counts))

    def test_chunk_writer_from_private_method_is_attributed_to_that_method(self) -> None:
        counts = scan.parse_javap_output(JAVAP_SAMPLE, scan.TARGET_METHODS)
        chunk = [key for key in counts if key[2] == "method_12010"]
        self.assertEqual(len(chunk), 1)
        self.assertEqual(chunk[0][4], "private void method_2();")


if __name__ == "__main__":
    unittest.main()
