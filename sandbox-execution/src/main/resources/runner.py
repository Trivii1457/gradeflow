import base64, ctypes, json, os, resource, signal, subprocess, sys, tempfile, time

# Contract: JSON job on stdin, one JSON result list on stdout. Nothing here may assume Docker: it also
# runs in a VM as an unprivileged user.
# shortcut: a student who kills this runner or fills /tmp only invalidates their own output (the host
# raises SandboxException); no defense is built for that. Upgrade if it ever hurts other students.
OUT, ERR = 16384, 4096
resource.setrlimit(resource.RLIMIT_FSIZE, (1 << 20, 1 << 20))  # bounds endless output
# PR_SET_DUMPABLE=0: student code has this uid, and must not read the other stdins in /proc/<runner>/mem or fd
if ctypes.CDLL(None).prctl(4, 0, 0, 0, 0) != 0:
    sys.exit('prctl failed')
job = json.load(sys.stdin)
deadline = time.monotonic() + job['totalSeconds']
results = []


def head(f, limit):
    f.seek(0)
    return base64.b64encode(f.read(limit)).decode()


def kill_everything_else(main):
    # kill(-1) reaches every process of this uid, including ones that called setsid; the runner itself
    # is spared. Needs no root, and reaping covers the case where the runner is PID 1 (orphans land here).
    try:
        os.kill(-1, signal.SIGKILL)
    except ProcessLookupError:
        pass
    main.wait()
    try:
        while os.waitpid(-1, 0):
            pass
    except ChildProcessError:
        pass


for stdin in job['stdins']:
    limit = min(job['testSeconds'], deadline - time.monotonic())
    if limit <= 0:
        results.append({'exitCode': -1, 'stdout': '', 'stderr': '', 'durationMs': 0, 'timedOut': True})
        continue
    with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as work, \
            tempfile.TemporaryFile() as inp, tempfile.TemporaryFile() as out, tempfile.TemporaryFile() as err:
        for path, content in job['files'].items():
            target = os.path.join(work, path)
            os.makedirs(os.path.dirname(target), exist_ok=True)
            with open(target, 'w', encoding='utf-8', newline='') as f:
                f.write(content)
        inp.write(stdin.encode())
        inp.seek(0)
        start = time.monotonic()
        p = subprocess.Popen([sys.executable, 'main.py'], cwd=work, stdin=inp, stdout=out, stderr=err,
                             env={'PATH': os.environ.get('PATH', ''), 'PYTHONIOENCODING': 'utf-8',
                                  'PYTHONDONTWRITEBYTECODE': '1'})
        timed_out = False
        try:
            p.wait(limit)
        except subprocess.TimeoutExpired:
            timed_out = True
        kill_everything_else(p)
        results.append({'exitCode': p.returncode, 'stdout': head(out, OUT), 'stderr': head(err, ERR),
                        'durationMs': int((time.monotonic() - start) * 1000), 'timedOut': timed_out})

json.dump(results, sys.stdout)
