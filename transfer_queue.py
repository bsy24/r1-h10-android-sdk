"""Local journal of explicitly submitted sessions. All mutations run on the BLE loop."""
import asyncio
from copy import deepcopy
import json
import os
import re
import time

from bleak.exc import BleakError
import motion_transfer as motion
from motion_cloud import pinned_id, CloudUnavailable


def retryable(exc):
    return (isinstance(exc, (TimeoutError, ConnectionError, BleakError, CloudUnavailable))
            or isinstance(exc, OSError) and (getattr(exc, "winerror", None) is not None
                                            or exc.errno is None)
            or isinstance(exc, LookupError) and str(exc).startswith("未发现 "))


def write_json(path, data):
    tmp = path.with_suffix(".json.tmp")
    with tmp.open("w", encoding="utf8") as out:
        json.dump(data, out, ensure_ascii=False)
        out.flush()
        os.fsync(out.fileno())
    tmp.replace(path)


class TransferQueue:
    def __init__(self, manager, path):
        self.manager = manager
        self.path = path
        self.pending = {}
        self.wake = {}

    def save(self):
        if self.path is not None:
            write_json(self.path, self.pending)

    def submit(self, jobs):
        # Commit every board in the selection before starting any Bluetooth work.
        for name, job in jobs.items():
            if job["session"]:
                self.pending[name] = job
        try:
            if any(job["session"] for job in jobs.values()):
                self.save()
        except Exception:
            for name in jobs:
                self.pending.pop(name, None)
            raise
        for name, job in jobs.items():
            self.launch(name, job)
        return deepcopy(jobs)

    def launch(self, name, job):
        self.manager.jobs[name] = job
        self.wake[name] = asyncio.Event()
        task = asyncio.create_task(self.run(name, job))
        self.manager.tasks.add(task)
        task.add_done_callback(self.manager.tasks.discard)

    async def restore(self):
        if not self.path.is_file():
            return
        data = json.loads(self.path.read_text(encoding="utf8"))
        for name, job in data.items():
            if not re.fullmatch(r"Capsule-[A-F0-9]{12}", name) or job["action"] not in ("batch","send","retry"):
                raise ValueError("本机待传清单无效")
            ids = job.get("batch", [job["session"]])
            if not ids or len(set(ids)) != len(ids) or set(ids) != set(job["labels"]):
                raise ValueError("本机待传记录不完整")
            for sid in ids:
                label = job["labels"][sid]
                info = job["details"][sid]
                if (not motion.SESSION.fullmatch(sid)
                        or not re.fullmatch("[0-9a-f]{64}", label["sha"])
                        or motion.label_for(info, label["sport"], label["day"]) != label
                        or sid.endswith(".partial") and label.get("calibrations") != 1):
                    raise ValueError("本机待传记录校验失败")
                # Receipts are written before SD cleanup, even if we crashed mid-cleanup.
                receipt = motion.read_receipt(motion.CACHE / name / sid, label)
                if receipt and (not receipt.get("remote") or any(receipt.get(k) != v for k, v in label.items())):
                    raise ValueError("本机回执与选定的运动或日期不符")
                info["receipt"] = receipt
            job.update(busy=True, text="恢复传输", attempts={}, failures={})
            job.pop("retry_at", None)
            job.pop("error", None)
        self.pending = data
        for name, job in data.items():
            self.launch(name, job)

    def stop(self, name, job_id):
        job = self.pending.get(name)
        if not job or job["id"] != job_id:
            raise ValueError("任务已变化，请刷新")
        del self.pending[name]
        try:
            self.save()
        except Exception:
            self.pending[name] = job
            raise
        job.update(stopping=True, text="正在停止")
        self.wake[name].set()
        return deepcopy(job)

    async def run(self, name, job):
        try:
            async with self.manager.lock(name):
                if job["action"] == "list":
                    try:
                        result = await motion.transfer(self.manager, name, None, lambda text: job.update(text=text))
                        job.update(result, text="已读取")
                    except Exception as exc:
                        job["error"] = (str(exc) or "操作超时")[:160]
                        details = await asyncio.to_thread(motion.previous_uploads, name)
                        if details:
                            job.update(offline=True, details=details, sessions=list(details))
                else:
                    await self.process(name, job)
        except Exception as exc:
            job["error"] = (str(exc) or type(exc).__name__)[:160]
        finally:
            # Keep the last durable snapshot when the event loop shuts down mid-transfer.
            interrupted = asyncio.current_task().cancelling()
            job["busy"] = False
            self.wake.pop(name, None)
            if job.get("stopping"):
                job.update(text="已停止", error="已停止，保留下载断点")
            if name in self.pending and not interrupted:
                del self.pending[name]
                self.save()

    async def process(self, name, job):
        def pending(sid):
            receipt = job["details"][sid].get("receipt")
            return not receipt or receipt.get("ring_pending", {}).get("job") == job["id"]

        todo = [s for s in job["labels"] if pending(s)]
        if not todo:
            job.update(text="已上传", receipt=job["details"][job["session"]]["receipt"])
            return
        while todo and not job.get("stopping"):
            again = []
            for sid in todo:
                if job.get("stopping"):
                    return
                label = job["labels"][sid]
                job.update(session=sid, label=label, text="排队中")
                job.pop("retry_at", None)
                job.pop("receipt", None)
                job.pop("remote", None)

                def progress(text):
                    if job.get("stopping") and text not in ("校验云端文件", "清理 SD 卡"):
                        raise InterruptedError("已停止")
                    job["text"] = text

                try:
                    # Waiting between retries must never occupy a transfer slot.
                    async with self.manager.batch_slots:
                        progress("连接中")
                        if job["library"] != pinned_id():
                            raise ValueError("云盘资料库已变更，请核对后重新选择")
                        receipt = job["details"][sid].get("receipt")
                        if receipt:
                            import ring_cleanup
                            await ring_cleanup.complete(self.manager, motion.CACHE / name / sid,
                                                        job, receipt, progress)
                            result = {"remote": receipt["remote"], "receipt": receipt}
                        elif job["action"] == "retry" or sid in job["archives"]:
                            result = await motion.upload(self.manager, motion.CACHE / name / sid, label, progress)
                        else:
                            result = await motion.transfer(self.manager, name, sid, progress, label)
                    receipt = result["receipt"]
                    job.update(result)
                    job["details"][sid] = dict(job["details"][sid], receipt=receipt)
                    job["failures"].pop(sid, None)
                    job["attempts"].pop(sid, None)
                    job["text"] = ("已上传，清理待确认" if receipt.get("cleanup_error") or receipt.get("ring_cleanup_error")
                                   else "已上传并清理" if receipt.get("cleared") else "已上传")
                except Exception as exc:
                    if job.get("stopping"):
                        return
                    error = (str(exc) or "操作超时")[:160]
                    job["failures"][sid] = error
                    if self.path is not None and retryable(exc):
                        getattr(self.manager, "nearby", {}).pop(name, None)
                        job["attempts"][sid] = job["attempts"].get(sid, 0) + 1
                        again.append(sid)
                        self.save()
                    elif (len(job["labels"]) == 1 and not job["details"][sid].get("receipt")
                          and job["text"] in ("上传云盘", "校验云端文件")):
                        job["retry"] = sid
            todo = again
            if todo and not job.get("stopping"):
                sid = todo[0]
                count = job["attempts"][sid]
                delay = min(120, 5 * 2**min(5, count-1))
                job.update(session=sid, label=job["labels"][sid], retry_at=time.time()+delay,
                           text=f"等待重试 · 第 {count} 次 · {job['failures'][sid]}")
                try:
                    await asyncio.wait_for(self.wake[name].wait(), delay)
                except TimeoutError:
                    pass
        if job["failures"]:
            job["error"] = next(iter(job["failures"].values()))
