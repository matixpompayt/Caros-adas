# Wypisuje wejścia/wyjścia modeli (diagnostyka w Actions)
import glob, sys
try:
    from ai_edge_litert.interpreter import Interpreter
except Exception:
    try:
        from tflite_runtime.interpreter import Interpreter
    except Exception as e:
        print("brak interpretera TFLite:", e); sys.exit(0)
for f in sorted(glob.glob("app/src/main/assets/*.tflite")):
    try:
        it = Interpreter(model_path=f); it.allocate_tensors()
        print("==", f)
        for d in it.get_input_details(): print("  in ", d["name"], d["shape"], d["dtype"].__name__, d["quantization"])
        for d in it.get_output_details(): print("  out", d["name"], d["shape"], d["dtype"].__name__)
    except Exception as e:
        print("==", f, "BŁĄD", e)
