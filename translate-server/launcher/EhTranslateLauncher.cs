using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;

namespace EhTranslateLauncher
{
    internal static class Program
    {
        private delegate bool ConsoleCtrlDelegate(int ctrlType);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool SetConsoleCtrlHandler(ConsoleCtrlDelegate handler, bool add);

        private static Process _llamaProc;
        private static Process _uvicornProc;
        private static int _shuttingDown;
        private static ConsoleCtrlDelegate _ctrlHandler;

        private static int Main(string[] args)
        {
            Console.OutputEncoding = Encoding.UTF8;
            Console.Title = "EhTranslate Local Server & WebUI Launcher";

            bool noBrowser = false;
            foreach (string arg in args)
            {
                if (string.Equals(arg, "--no-browser", StringComparison.OrdinalIgnoreCase))
                {
                    noBrowser = true;
                }
            }

            string baseDir = AppDomain.CurrentDomain.BaseDirectory.TrimEnd('\\', '/');
            Dictionary<string, string> envVars = LoadDotEnv(Path.Combine(baseDir, ".env"));

            int llamaPort = ParseInt(GetEnv(envVars, "EH_TRANSLATE_LLAMA_PORT", "8080"), 8080);
            int serverPort = ParseInt(GetEnv(envVars, "EH_TRANSLATE_PORT", "5050"), 5050);
            string bindHost = GetEnv(envVars, "EH_TRANSLATE_HOST", "0.0.0.0");
            string modelAlias = GetEnv(envVars, "EH_TRANSLATE_LLM_MODEL", "sakura-14b");
            string webUiUrl = "http://127.0.0.1:" + serverPort + "/";
            string healthUrl = webUiUrl + "v1/health";

            if (ProbeOk(healthUrl, 1000))
            {
                Console.WriteLine("Server is already running at " + webUiUrl);
                if (!noBrowser)
                {
                    OpenBrowser(webUiUrl);
                }
                return 0;
            }

            string llamaExe = Path.Combine(baseDir, @"bin\llama-cpp\llama-server.exe");
            string modelPath = FindModel(Path.Combine(baseDir, "models"));
            string venvPython = Path.Combine(baseDir, @".venv\Scripts\python.exe");

            if (!File.Exists(llamaExe))
            {
                Console.WriteLine("ERROR: llama-server.exe not found at: " + llamaExe);
                return 1;
            }
            if (string.IsNullOrEmpty(modelPath) || !File.Exists(modelPath))
            {
                Console.WriteLine("ERROR: No GGUF model found in: " + Path.Combine(baseDir, "models"));
                return 1;
            }
            if (!File.Exists(venvPython))
            {
                Console.WriteLine("ERROR: Virtualenv Python not found at: " + venvPython);
                return 1;
            }

            _ctrlHandler = ctrlType =>
            {
                ShutdownAll();
                return false;
            };
            SetConsoleCtrlHandler(_ctrlHandler, true);
            AppDomain.CurrentDomain.ProcessExit += (sender, eventArgs) => ShutdownAll();

            try
            {
                Console.WriteLine("[1/2] Starting Sakura llama-server on 127.0.0.1:" + llamaPort + " ...");
                Console.WriteLine("      Model: " + Path.GetFileName(modelPath));

                var llamaInfo = new ProcessStartInfo
                {
                    FileName = llamaExe,
                    Arguments = string.Format(
                        "-m \"{0}\" --host 127.0.0.1 --port {1} -ngl 99 -c 4096 --reasoning off --alias {2}",
                        modelPath,
                        llamaPort,
                        modelAlias
                    ),
                    WorkingDirectory = baseDir,
                    UseShellExecute = false,
                    CreateNoWindow = false
                };
                ApplyEnv(llamaInfo, envVars);
                _llamaProc = Process.Start(llamaInfo);

                string modelsUrl = "http://127.0.0.1:" + llamaPort + "/v1/models";
                if (!WaitForUrl(modelsUrl, _llamaProc, 120))
                {
                    Console.WriteLine("ERROR: llama-server failed to become ready.");
                    ShutdownAll();
                    return 1;
                }
                Console.WriteLine("      Sakura llama-server is READY.");

                Console.WriteLine("[2/2] Starting EhTranslate WebUI & Gateway on " + bindHost + ":" + serverPort + " ...");
                var uvInfo = new ProcessStartInfo
                {
                    FileName = venvPython,
                    Arguments = string.Format("-m uvicorn app.main:app --host {0} --port {1}", bindHost, serverPort),
                    WorkingDirectory = baseDir,
                    UseShellExecute = false,
                    CreateNoWindow = false
                };
                ApplyEnv(uvInfo, envVars);
                _uvicornProc = Process.Start(uvInfo);

                if (!WaitForUrl(healthUrl, _uvicornProc, 60))
                {
                    Console.WriteLine("ERROR: EhTranslate gateway failed to become ready.");
                    ShutdownAll();
                    return 1;
                }

                Console.WriteLine();
                Console.WriteLine("==========================================================");
                Console.WriteLine("  EhTranslate Server is RUNNING!");
                Console.WriteLine("  Local WebUI: " + webUiUrl);
                Console.WriteLine("  Close this window or press Ctrl+C to stop both services.");
                Console.WriteLine("==========================================================");
                Console.WriteLine();

                if (!noBrowser)
                {
                    OpenBrowser(webUiUrl);
                }

                while (true)
                {
                    if (_uvicornProc.HasExited)
                    {
                        Console.WriteLine("Gateway exited with code " + _uvicornProc.ExitCode);
                        break;
                    }
                    if (_llamaProc.HasExited)
                    {
                        Console.WriteLine("llama-server exited with code " + _llamaProc.ExitCode);
                        break;
                    }
                    Thread.Sleep(1000);
                }
                return 0;
            }
            catch (Exception ex)
            {
                Console.WriteLine("ERROR: " + ex.Message);
                return 1;
            }
            finally
            {
                ShutdownAll();
            }
        }

        private static string FindModel(string modelsDir)
        {
            if (!Directory.Exists(modelsDir)) return null;
            string p14b = Path.Combine(modelsDir, "sakura-14b-qwen3-v2.0beta1-iq4xs.gguf");
            if (File.Exists(p14b)) return p14b;
            string p7b = Path.Combine(modelsDir, "sakura-7b-qwen2.5-v1.0-q6k.gguf");
            if (File.Exists(p7b)) return p7b;
            string[] sakura = Directory.GetFiles(modelsDir, "sakura*.gguf");
            if (sakura.Length > 0) return sakura[0];
            string[] any = Directory.GetFiles(modelsDir, "*.gguf");
            return any.Length > 0 ? any[0] : null;
        }

        private static Dictionary<string, string> LoadDotEnv(string path)
        {
            var dict = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
            if (!File.Exists(path)) return dict;
            foreach (string raw in File.ReadAllLines(path, Encoding.UTF8))
            {
                string line = raw.Trim();
                if (line.Length == 0 || line.StartsWith("#")) continue;
                int eq = line.IndexOf('=');
                if (eq < 1) continue;
                string key = line.Substring(0, eq).Trim();
                string val = line.Substring(eq + 1).Trim();
                if (val.Length >= 2 &&
                    ((val.StartsWith("\"") && val.EndsWith("\"")) ||
                     (val.StartsWith("'") && val.EndsWith("'"))))
                {
                    val = val.Substring(1, val.Length - 2);
                }
                dict[key] = val;
            }
            return dict;
        }

        private static string GetEnv(Dictionary<string, string> dotEnv, string key, string fallback)
        {
            string val = Environment.GetEnvironmentVariable(key);
            if (!string.IsNullOrEmpty(val)) return val;
            if (dotEnv.TryGetValue(key, out val) && !string.IsNullOrEmpty(val)) return val;
            return fallback;
        }

        private static int ParseInt(string raw, int fallback)
        {
            int n;
            return int.TryParse(raw, out n) && n > 0 ? n : fallback;
        }

        private static void ApplyEnv(ProcessStartInfo info, Dictionary<string, string> dotEnv)
        {
            foreach (KeyValuePair<string, string> kv in dotEnv)
            {
                info.EnvironmentVariables[kv.Key] = kv.Value;
            }
            info.EnvironmentVariables["NO_PROXY"] = "127.0.0.1,localhost";
            info.EnvironmentVariables["no_proxy"] = "127.0.0.1,localhost";
        }

        private static bool ProbeOk(string url, int timeoutMs)
        {
            try
            {
                var req = (HttpWebRequest)WebRequest.Create(url);
                req.Proxy = null;
                req.Timeout = timeoutMs;
                req.ReadWriteTimeout = timeoutMs;
                using (var resp = (HttpWebResponse)req.GetResponse())
                {
                    return (int)resp.StatusCode == 200;
                }
            }
            catch
            {
                return false;
            }
        }

        private static bool WaitForUrl(string url, Process proc, int timeoutSec)
        {
            DateTime deadline = DateTime.UtcNow.AddSeconds(timeoutSec);
            while (DateTime.UtcNow < deadline)
            {
                if (proc == null || proc.HasExited) return false;
                if (ProbeOk(url, 1500)) return true;
                Thread.Sleep(500);
            }
            return false;
        }

        private static void OpenBrowser(string url)
        {
            try
            {
                Process.Start(new ProcessStartInfo
                {
                    FileName = url,
                    UseShellExecute = true
                });
            }
            catch
            {
            }
        }

        private static void ShutdownAll()
        {
            if (Interlocked.Exchange(ref _shuttingDown, 1) != 0) return;
            StopProcess(ref _uvicornProc, "uvicorn");
            StopProcess(ref _llamaProc, "llama-server");
        }

        private static void StopProcess(ref Process proc, string name)
        {
            if (proc == null) return;
            try
            {
                if (!proc.HasExited)
                {
                    Console.WriteLine("Stopping " + name + " (PID " + proc.Id + ")...");
                    proc.Kill();
                    proc.WaitForExit(5000);
                }
            }
            catch
            {
            }
            finally
            {
                proc.Dispose();
                proc = null;
            }
        }
    }
}
