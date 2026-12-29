#!/usr/bin/env python3
"""SWUpdater 真机自动化回归测试（基于 ADB）。

用法：
    python scripts/device_regression.py --serial 192.168.0.230:5555 --apk app/build/outputs/apk/release/app-release.apk
    python scripts/device_regression.py --serial 192.168.0.230:5555 --quick      # 跳过耗时的完整抓取
    python scripts/device_regression.py --serial 192.168.0.230:5555 --capture    # 只跑抓取链路

覆盖：
  1. 安装包版本 / 线上 Release 一致性
  2. 启动与分段导航（版本 / 壁纸 / 抓取，互不串页）
  3. 动态取色设置与重新取色
  4. 停止抓取按钮即时恢复
  5. 完整抓取流程与 sw-exporter 输出格式、敏感字段剔除
  6. 检查更新：真实版本检查、发现新版本弹窗、下载渠道弹窗（防主题膨胀崩溃）
"""

import argparse
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import urllib.request
from pathlib import Path

PKG = "com.swupdater"
GAME = "com.com2us.smon.normal.freefull.google.kr.android.common"
RELEASE_API = "https://api.github.com/repos/michaelggr/SWUpdater/releases/latest"


class Result:
    def __init__(self, name):
        self.name = name
        self.status = "PASS"
        self.detail = ""
        self.error = ""
        self.duration = 0.0

    def fail(self, msg):
        self.status = "FAIL"
        self.error = msg
        if not self.detail:
            self.detail = msg
        return self


class Runner:
    def __init__(self, serial, apk=None, reinstall=False):
        self.serial = serial
        self.apk = apk
        self.results = []
        self.orig_timeout = None
        if reinstall and apk:
            self.cmd("install", "-r", apk, check=False)

    def reconnect(self):
        """WiFi ADB 偶发掉线时尝试重连并等待设备就绪。"""
        if ":" not in self.serial:
            return False
        subprocess.run(["adb", "connect", self.serial], capture_output=True, text=True, timeout=15)
        for _ in range(6):
            st = subprocess.run(["adb", "-s", self.serial, "get-state"],
                                capture_output=True, text=True, encoding="utf-8",
                                errors="replace", timeout=10)
            if st.returncode == 0 and st.stdout.strip() == "device":
                return True
            time.sleep(1.0)
        return False

    def cmd(self, *args, check=True, timeout=60):
        for attempt in range(2):
            try:
                r = subprocess.run(["adb", "-s", self.serial, *args],
                                   capture_output=True, text=True, encoding="utf-8",
                                   errors="replace", timeout=timeout)
            except subprocess.TimeoutExpired:
                if attempt == 0 and self.reconnect():
                    continue
                raise
            combined = f"{r.stdout}\n{r.stderr}"
            if attempt == 0 and ("device not found" in combined or "device offline" in combined):
                if self.reconnect():
                    continue
            if check and r.returncode != 0:
                raise RuntimeError(f"adb {' '.join(args)} 失败: {r.stdout} {r.stderr}")
            return r.stdout.strip()
        return ""

    def sh(self, *args, check=True, timeout=60):
        return self.cmd("shell", *args, check=check, timeout=timeout)

    def screen_size(self):
        if not getattr(self, "_size", None):
            out = self.sh("wm", "size", check=False)
            m = re.search(r"(\d+)x(\d+)", out)
            self._size = (int(m.group(1)), int(m.group(2))) if m else (1080, 1920)
        return self._size

    def swipe(self, x1r, y1r, x2r, y2r, duration=250):
        w, h = self.screen_size()
        self.sh("input", "swipe",
                str(int(w * x1r)), str(int(h * y1r)),
                str(int(w * x2r)), str(int(h * y2r)),
                str(duration), check=False)

    def set_auto_stop(self, enabled):
        """通过 run-as 直接写入抓取自动停止开关（仅 Debug 包可用）"""
        import base64
        val = "true" if enabled else "false"
        xml = ('<?xml version="1.0" encoding="utf-8"?>'
               f'<map><boolean name="capture_auto_stop" value="{val}" /></map>')
        b64 = base64.b64encode(xml.encode("utf-8")).decode("ascii")
        self.sh("am", "force-stop", PKG, check=False)
        self.cmd("shell",
                 f"run-as {PKG} sh -c 'echo {b64} | base64 -d > shared_prefs/sw_updater_capture.xml'",
                 check=False)

    def wake(self):
        power = self.sh("dumpsys", "power", check=False)
        self.sh("input", "keyevent", "KEYCODE_WAKEUP", check=False)
        if "mWakefulness=Asleep" in power or "mWakefulness=Dozing" in power:
            self.swipe(0.5, 0.9, 0.5, 0.3, 300)
            time.sleep(1.5)
        else:
            time.sleep(0.3)
        # 屏幕可能已亮但处于锁屏，补一次上滑解锁
        win = self.sh("dumpsys", "window", check=False)
        if "isStatusBarKeyguard=true" in win or "mShowingLockscreen=true" in win:
            self.swipe(0.5, 0.9, 0.5, 0.3, 300)
            time.sleep(1.0)

    def dump(self, retries=4):
        for attempt in range(retries):
            # 先删旧文件，避免 dump 失败时误读到上一帧的界面快照
            self.cmd("shell", "rm", "-f", "/sdcard/w.xml", check=False)
            dump_err = self.cmd("shell", "uiautomator", "dump", "/sdcard/w.xml", check=False)
            out = self.sh("cat", "/sdcard/w.xml", check=False)
            if "<hierarchy" in out and out.rstrip().endswith("</hierarchy>"):
                items = []
                for node in re.findall(r"<node\b[^>]*>", out):
                    text = re.search(r'text="([^"]*)"', node)
                    bounds = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node)
                    checked = re.search(r'checked="(true|false)"', node)
                    items.append({
                        "text": text.group(1) if text else "",
                        "bounds": tuple(map(int, bounds.groups())) if bounds else None,
                        "checked": checked.group(1) == "true" if checked else False,
                    })
                return items
            # 应用刚启动时 AccessibilityBridge 可能尚未就绪，稍等后重试
            if "null root node" in dump_err:
                time.sleep(1.0)
                continue
            # 长时间测试屏幕可能重新锁屏，唤醒并滑动解锁后重试
            self.sh("input", "keyevent", "KEYCODE_WAKEUP", check=False)
            self.swipe(0.5, 0.9, 0.5, 0.3, 300)
            time.sleep(0.8)
        raise RuntimeError("uiautomator dump 失败")

    def texts(self):
        return [i["text"] for i in self.dump() if i["text"]]

    def find(self, text):
        for i in self.dump():
            if i["text"] == text or (text in i["text"] and i["text"]):
                return i
        return None

    def tap_text(self, text, exact=True, timeout=10):
        end = time.time() + timeout
        while time.time() < end:
            items = self.dump()
            # 精确文本优先：避免「立即下载」误命中弹窗正文里的「是否立即下载新版本」
            cands = [i for i in items if i["bounds"] and i["text"] == text]
            if not cands:
                cands = [i for i in items if i["bounds"] and i["text"] and text in i["text"]]
            if cands:
                x1, y1, x2, y2 = cands[0]["bounds"]
                self.sh("input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
                return True
            time.sleep(0.4)
        raise RuntimeError(f"未找到可点击控件: {text}")

    def tap_until(self, text, expect, timeout=12):
        """点击控件并等待预期文案出现，必要时重试以规避界面动画/惯性滚动。"""
        end = time.time() + timeout
        while time.time() < end:
            try:
                self.tap_text(text, timeout=2)
            except RuntimeError:
                pass
            if self.wait_text(expect, 3.0):
                return True
            time.sleep(0.4)
        raise RuntimeError(f"点击「{text}」后未出现「{expect}」")

    def wait_text(self, text, timeout=20, absent=False):
        end = time.time() + timeout
        while time.time() < end:
            found = self.find(text) is not None
            if found != absent:
                return True
            time.sleep(0.5)
        return False

    def launch(self, pkg):
        self.sh("monkey", "-p", pkg, "-c", "android.intent.category.LAUNCHER", "1", check=False)
        time.sleep(1.0)

    def current_activity(self):
        out = self.sh("dumpsys", "activity", "activities", check=False)
        m = re.search(r"mResumedActivity:.*?u0 ([\w./]+)", out)
        return m.group(1) if m else ""

    def is_debuggable(self):
        r = subprocess.run(["adb", "-s", self.serial, "shell", "run-as", PKG, "true"],
                           capture_output=True, text=True, encoding="utf-8", errors="replace")
        return r.returncode == 0 and "not debuggable" not in (r.stderr or "").lower()

    def start_test(self, name):
        r = Result(name)
        self.results.append(r)
        t0 = time.time()
        return r, t0

    def finish_test(self, r, t0):
        r.duration = round(time.time() - t0, 2)

    def run(self, quick=False, capture_only=False, check_release=True):
        try:
            self.orig_timeout = self.sh("settings", "get", "system", "screen_off_timeout", check=False)
            self.sh("settings", "put", "system", "screen_off_timeout", "600000", check=False)
            self.wake()
            if not capture_only:
                self.test_launch()
                self.test_tabs()
                self.test_dynamic_color()
                self.test_settings()
                self.test_update_check()
                self.test_manual_stop()
            self.test_full_capture()
            self.test_export_history_share()
            self.test_capture_exception_branches()
            if check_release and not capture_only:
                self.test_release()
        finally:
            if self.orig_timeout:
                self.sh("settings", "put", "system", "screen_off_timeout", self.orig_timeout, check=False)
        return self.results

    # ---------------- 用例 ----------------

    def test_launch(self):
        r, t0 = self.start_test("启动与版本")
        self.sh("am", "force-stop", GAME, check=False)
        self.sh("am", "force-stop", PKG, check=False)
        self.launch(PKG)
        ok = False
        for _ in range(30):
            if "com.swupdater/.ui.MainActivity" in self.current_activity():
                ok = True
                break
            time.sleep(0.5)
        if not ok:
            r.fail(f"MainActivity 未启动，当前: {self.current_activity()}")
        else:
            ver = self.sh("dumpsys", "package", PKG)
            m = re.search(r"versionName=(\S+)", ver)
            r.detail = f"versionName={m.group(1) if m else '?'}"
            if self.apk and m:
                aapt = self._aapt_version(self.apk)
                if aapt and aapt != m.group(1):
                    r.fail(f"APK 版本 {aapt} 与已安装 {m.group(1)} 不一致")
        self.finish_test(r, t0)

    @staticmethod
    def _aapt_version(apk):
        sdk = os.environ.get("ANDROID_HOME", "")
        if not sdk:
            return None
        cands = sorted(Path(sdk, "build-tools").glob("*/aapt2 dump badging"), reverse=True)
        if not cands:
            return None
        try:
            out = subprocess.run([str(cands[0]).split()[0], "dump", "badging", str(apk)],
                                 capture_output=True, text=True).stdout
            m = re.search(r"versionName='([^']+)'", out)
            return m.group(1) if m else None
        except Exception:
            return None

    def test_tabs(self):
        r, t0 = self.start_test("分段导航（版本/壁纸/抓取）")
        try:
            self.wake()
            self.ensure_main_foreground()
            # 上一个用例可能停在抓取页/壁纸页，先切回版本页再断言
            if not self.wait_text("检查更新", 2):
                try:
                    self.tap_until("版本", "检查更新", timeout=15)
                except RuntimeError:
                    pass
            if not self.wait_text("检查更新", 15):
                r.fail("版本页未显示「检查更新」")
                return self.finish_test(r, t0)
            # 壁纸页
            self.tap_text("壁纸")
            if not self.wait_text("换一张", 8):
                r.fail("点击壁纸页后未显示「换一张」")
                return self.finish_test(r, t0)
            if self.find("检查更新"):
                r.fail("壁纸页串显了版本页内容（检查更新）")
                return self.finish_test(r, t0)
            # 抓取页
            self.tap_text("抓取")
            if not self.wait_text("开始抓取", 8):
                r.fail("点击抓取页后未显示「开始抓取」")
                return self.finish_test(r, t0)
            if self.find("换一张"):
                r.fail("抓取页串显了壁纸页内容（换一张）")
                return self.finish_test(r, t0)
            # 回到版本页
            self.tap_text("版本")
            if not self.wait_text("检查更新", 8):
                r.fail("返回版本页失败")
                return self.finish_test(r, t0)
            r.detail = "三页切换正常，无串页"
        except Exception as e:
            r.fail(str(e))
        self.finish_test(r, t0)

    def wait_log(self, needle, timeout=30):
        end = time.time() + timeout
        while time.time() < end:
            logs = self.cmd("logcat", "-d", "-t", "300", check=False)
            if needle in logs:
                return True
            time.sleep(1.0)
        return False

    def go_capture_tab(self, timeout=20):
        """切到抓取页并等待「开始抓取」或「停止抓取」按钮出现。

        注意：单次 uiautomator dump 在低电量/慢速 ADB 下可能耗时 3~18 秒，
        因此不能用短 wait_text 做探测，必须让等待预算覆盖一次完整 dump。
        """
        end = time.time() + timeout
        while time.time() < end:
            items = self.dump()
            texts = [i["text"] for i in items if i["text"]]
            if "开始抓取" in texts or "停止抓取" in texts:
                return
            if "抓取" not in texts:
                time.sleep(0.5)
                continue
            # 已经在主界面：点击底部「抓取」页签，然后重新 dump 验证
            item = next(i for i in items if i["text"] == "抓取" and i["bounds"])
            x1, y1, x2, y2 = item["bounds"]
            self.sh("input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
            time.sleep(0.8)
        raise RuntimeError("抓取页未就绪")

    def ensure_capture_page(self, timeout=15):
        """确保当前处于抓取页（开始/停止按钮可见），必要时点击底部「抓取」页签。"""
        if self.wait_text("开始抓取", 1.0) or self.wait_text("停止抓取", 0.5):
            return True
        try:
            self.go_capture_tab(timeout=timeout)
            return True
        except RuntimeError:
            return False

    def ensure_main_foreground(self, timeout=12):
        """确保 SWUpdater 回到前台，若被游戏/设置页挡住则重新拉起。"""
        end = time.time() + timeout
        while time.time() < end:
            act = self.current_activity()
            if act.startswith(PKG):
                return True
            self.sh("am", "start", "-n", PKG + "/.ui.MainActivity", check=False)
            time.sleep(1.0)
        return self.current_activity().startswith(PKG)

    def scroll_to_top(self, times=4):
        for _ in range(times):
            self.swipe(0.5, 0.2, 0.5, 0.88, 250)
            time.sleep(0.25)

    def scroll_to_text(self, text, max_swipes=16):
        """从顶部向下滚动，返回首次出现的目标控件。"""
        self.scroll_to_top(3)
        for _ in range(max_swipes):
            item = self.find(text)
            if item:
                return item
            self.swipe(0.5, 0.8, 0.5, 0.3, 200)
            time.sleep(0.25)
        raise RuntimeError(f"滚动后仍未找到控件: {text}")

    def test_dynamic_color(self):
        r, t0 = self.start_test("动态取色设置")
        try:
            self.sh("am", "start", "-n", f"{PKG}/.ui.SettingsActivity", check=False)
            time.sleep(1.0)
            self.scroll_to_top()
            if not self.wait_text("动态取色（Material You）", 15):
                r.fail("设置页未显示动态取色开关")
                return self.finish_test(r, t0)
            seed = [t for t in self.texts() if "壁纸主色提取" in t]
            if not seed:
                r.fail("动态取色未显示壁纸主色提取摘要")
                return self.finish_test(r, t0)
            self.tap_text("立即重新取色")
            time.sleep(1.5)
            r.detail = seed[0]
        except Exception as e:
            r.fail(str(e))
        self.finish_test(r, t0)

    def test_settings(self):
        r, t0 = self.start_test("设置项完整性")
        try:
            self.sh("am", "force-stop", PKG, check=False)
            self.sh("am", "start", "-n", f"{PKG}/.ui.SettingsActivity", check=False)
            time.sleep(1.0)
            self.scroll_to_top(6)
            needed = ["抓取后自动停止", "保留 CA 证书", "深浅色模式", "静态主题风格", "应用版本", "检查更新"]
            texts = []
            # 双向扫描，避免惯性/边界导致漏扫某一屏
            for _ in range(14):
                texts.extend(self.texts())
                self.swipe(0.5, 0.85, 0.5, 0.35, 200)
                time.sleep(0.25)
            for _ in range(14):
                texts.extend(self.texts())
                self.swipe(0.5, 0.35, 0.5, 0.85, 200)
                time.sleep(0.25)
            missing = [n for n in needed if not any(n in t for t in texts)]
            if missing:
                r.fail("缺少设置项: " + ", ".join(missing))
            else:
                r.detail = f"{len(needed)} 项关键设置齐全"
        except Exception as e:
            r.fail(str(e))
        self.finish_test(r, t0)

    def test_update_check(self):
        r, t0 = self.start_test("检查更新：版本弹窗与下载渠道")
        try:
            self.wake()
            # 1) 真实检查更新链路：点「应用版本」应弹新版本对话框或提示已是最新，不能报检查失败
            self.sh("am", "force-stop", PKG, check=False)
            self.cmd("logcat", "-c", check=False)
            self.sh("am", "start", "-n", f"{PKG}/.ui.SettingsActivity", check=False)
            time.sleep(1.0)
            self.scroll_to_text("应用版本")
            self.tap_text("应用版本", timeout=8)
            outcome = None
            deadline = time.time() + 40
            while time.time() < deadline:
                joined = " ".join(self.texts())
                if "发现新版本" in joined:
                    outcome = "发现新版本"
                    break
                if "已是最新版本" in joined:
                    outcome = "已是最新版本"
                    break
                if "检查更新失败" in joined or "检查失败" in joined:
                    outcome = "检查失败"
                    break
                time.sleep(0.5)
            log = self.sh("logcat", "-d", "-t", "3000", check=False)
            if "Too many attribute references" in log or "Error inflating" in log:
                r.fail("检查更新弹窗膨胀失败（主题属性循环引用）")
                return self.finish_test(r, t0)
            if outcome is None:
                r.fail("点击「应用版本」40 秒内未出现任何检查结果")
                return self.finish_test(r, t0)
            if outcome == "检查失败":
                r.fail("检查更新失败（网络或接口异常，见 logcat）")
                return self.finish_test(r, t0)

            # 若真的发现新版本，验证确认弹窗可正常渲染并关闭
            if outcome == "发现新版本":
                if not (self.find("立即下载") and self.find("稍后")):
                    r.fail("新版本确认弹窗缺少「立即下载」或「稍后」按钮")
                    return self.finish_test(r, t0)
                self.tap_text("稍后", timeout=6)
                time.sleep(0.5)

            # 2) Debug 包强制弹出更新确认 + 下载渠道弹窗，覆盖已是最新版本时的弹窗链路
            if not self.is_debuggable():
                note = "确认弹窗渲染正常" if outcome == "发现新版本" else "仅验证检查链路"
                r.detail = f"真实检查={outcome}，{note}；Release 包跳过强制弹窗入口"
                return self.finish_test(r, t0)
            self.sh("am", "force-stop", PKG, check=False)
            self.cmd("logcat", "-c", check=False)
            self.sh("am", "start", "-n", f"{PKG}/.ui.SettingsActivity",
                    "--ez", "sw_test_show_update_dialog", "true", check=False)
            if not self.wait_text("发现新版本 v9.9.9", 12):
                r.fail("强制更新弹窗未显示")
                return self.finish_test(r, t0)
            dialog_texts = " ".join(self.texts())
            for need in ("当前版本", "立即下载", "稍后"):
                if need not in dialog_texts:
                    r.fail(f"更新确认弹窗缺少「{need}」")
                    return self.finish_test(r, t0)
            self.tap_text("立即下载", timeout=8)
            if not self.wait_text("选择下载方式", 8):
                r.fail("点击「立即下载」后未出现下载渠道弹窗")
                return self.finish_test(r, t0)
            channel_texts = " ".join(self.texts())
            for need in ("gh-proxy 加速（推荐）", "GitHub 下载", "ghgo 加速", "ghproxy 加速"):
                if need not in channel_texts:
                    r.fail(f"下载渠道弹窗缺少「{need}」")
                    return self.finish_test(r, t0)
            self.tap_text("取消", timeout=6)
            log2 = self.sh("logcat", "-d", "-t", "3000", check=False)
            if "Too many attribute references" in log2 or "Error inflating" in log2:
                r.fail("更新/渠道弹窗膨胀失败（主题属性循环引用）")
                return self.finish_test(r, t0)
            r.detail = f"真实检查={outcome}；强制更新弹窗与 4 个下载渠道渲染正常"
        except Exception as e:
            r.fail(str(e))
        self.finish_test(r, t0)

    def test_manual_stop(self):
        r, t0 = self.start_test("停止抓取按钮即时恢复")
        try:
            # 关闭自动停止，避免登录成功后自动结束导致手动停止按钮消失
            self.set_auto_stop(False)
            self.launch(PKG)
            self.ensure_main_foreground()
            self.go_capture_tab(timeout=25)
            self.tap_text("开始抓取")
            # 点击开始后应用会自动拉起游戏，游戏进程会抢占前台且会大幅拖慢 uiautomator；
            # 先等服务完成初始化，再结束游戏并拉回主界面检查「停止抓取」按钮。
            if not self.wait_log("抓取服务启动成功", 30):
                r.fail("抓取服务未成功启动（见 logcat）")
                return self.finish_test(r, t0)
            # 服务就绪广播会异步拉起游戏，等游戏启动完成后再结束，避免拉回主界面后又重启
            self.wait_log("游戏已启动", 10)
            self.sh("am", "force-stop", GAME, check=False)
            time.sleep(1.5)
            # 服务运行状态从系统服务表确认，再验证「停止抓取」按钮
            if not self.ensure_main_foreground():
                r.fail("无法将主界面拉回前台")
                return self.finish_test(r, t0)
            # 低电量/冷启动时界面渲染慢，先等待抓取页渲染出按钮
            if not self.wait_text("停止抓取", 12):
                r.fail("开始抓取后「停止抓取」未出现")
                return self.finish_test(r, t0)
            try:
                if not self.ensure_capture_page(timeout=15):
                    raise RuntimeError("抓取页未就绪")
                # 等待界面稳定（主界面重建/重新布局时按钮可能短暂位移），稍后再点击
                time.sleep(1.0)
                self.tap_text("停止抓取", timeout=8)
            except RuntimeError:
                r.fail("未找到可点击控件: 停止抓取")
                return self.finish_test(r, t0)
            if not self.wait_text("开始抓取", 6):
                r.fail("点击停止抓取后按钮超过 6 秒仍未恢复")
                return self.finish_test(r, t0)
            r.detail = "停止后按钮即时恢复"
        except Exception as e:
            r.fail(str(e))
        self.finish_test(r, t0)

    def test_full_capture(self):
        r, t0 = self.start_test("完整抓取流程与输出格式")
        tmp = tempfile.mkdtemp(prefix="swreg_")
        try:
            self.set_auto_stop(True)
            self.sh("am", "force-stop", GAME, check=False)
            self.sh("am", "force-stop", PKG, check=False)
            self.cmd("logcat", "-c", check=False)
            self.launch(PKG)
            self.ensure_main_foreground()
            # 冷启动后主界面可能尚未渲染完成，轮询等待抓取页按钮出现
            if not self.ensure_capture_page(timeout=30):
                r.fail("抓取页未就绪")
                return self.finish_test(r, t0)
            self.tap_text("开始抓取")
            # 等待代理启动
            ok = False
            for _ in range(40):
                log = self.sh("logcat", "-d", "-t", "600", check=False)
                if "抓取服务启动成功" in log:
                    ok = True
                    break
                time.sleep(0.5)
            if not ok:
                r.fail("抓取服务未成功启动（见 logcat）")
                return self.finish_test(r, t0)
            # 开始抓取会自动拉起游戏，不再重复 launch，避免打断登录流程触发 C:9
            # 等待落盘（sw-exporter 单文件格式：capture_latest.json / capture_*.json，顶层含 HubUserLogin 等业务键）
            target = None
            deadline = time.time() + 130
            while time.time() < deadline:
                files = self.cmd("shell", 'find /sdcard/Download/SWUpdater/capture -maxdepth 1 -name "*.json"',
                                 check=False)
                cands = []
                for path in files.splitlines():
                    path = path.strip()
                    if not path or path.endswith("capture_latest.json"):
                        continue
                    st = self.cmd("shell", f'stat -c "%Y %s %n" "{path}"', check=False)
                    parts = st.split(" ", 2)
                    if len(parts) == 3:
                        try:
                            mtime, size = int(parts[0]), int(parts[1])
                        except ValueError:
                            continue
                        if mtime >= t0 - 5 and size > 1000:
                            cands.append((mtime, path))
                if cands:
                    for _, path in sorted(cands, key=lambda x: x[0], reverse=True):
                        head = self.cmd("shell", f'head -c 3000 "{path}"', check=False)
                        if '"wizard_id"' in head:
                            target = path
                            break
                    if target:
                        # 确认文件写入完成（等待大小稳定）
                        s1 = self.sh("stat", "-c", "%s", target, check=False)
                        time.sleep(1.5)
                        s2 = self.sh("stat", "-c", "%s", target, check=False)
                        if s1 == s2:
                            break
                        target = None
                time.sleep(2)
            if not target:
                r.fail("抓取 130 秒内未产出新 JSON 文件（可能触发 C:9 或登录失败）")
                return self.finish_test(r, t0)
            # 设备端快速校验格式（避免通过慢速 WiFi ADB 传输 10MB 文件）
            # 注意：head -c 在低电量/慢速 ADB 下可能超时，改用多次小步校验
            content = self.cmd("shell", f'head -c 2000000 "{target}"', check=False, timeout=90)
            if '"wizard_id"' not in content[:2000]:
                r.fail("输出缺少顶层 wizard_id（sw-exporter 格式不符）")
                return self.finish_test(r, t0)
            if '"unit_list"' not in content:
                # 兜底：unit_list 可能在文件较后位置，设备端 grep 确认
                has_unit = self.cmd("shell", f'grep -m1 -o \'"unit_list"\' "{target}"', check=False)
                if not has_unit.strip():
                    r.fail("输出缺少 unit_list（sw-exporter 格式不符）")
                    return self.finish_test(r, t0)
            # 导出文件对齐用户参考格式：保留 session_key，不得含 access_token/google_id
            leaked = self.cmd("shell",
                              f'grep -m1 -E \'"(access_token|google_id)"\' "{target}"',
                              check=False)
            if leaked.strip():
                r.fail("导出文件包含敏感字段: " + leaked.strip())
                return self.finish_test(r, t0)
            has_session = self.cmd("shell", f'grep -m1 -o \'"session_key"\' "{target}"', check=False)
            if not has_session.strip():
                r.fail("导出文件缺少 session_key（与用户参考格式不一致）")
                return self.finish_test(r, t0)
            # 聚合文件仍需彻底脱敏
            agg_leak = self.cmd("shell",
                                'grep -m1 -E \'"(session_key|access_token)"\' '
                                '"/sdcard/Download/SWUpdater/capture/capture_latest.json"',
                                check=False)
            if agg_leak.strip():
                r.fail("聚合文件未脱敏: " + agg_leak.strip())
                return self.finish_test(r, t0)
            # 从 unit_list 区块内提取前 200 个 unit_id，校验升序
            unit_out = self.cmd("shell",
                                f'awk \'BEGIN{{RS="\\n"}} /"unit_list": \\[/{{p=1}} p{{print; n++}} n>200{{exit}}\' "{target}"',
                                check=False)
            ids = [int(x) for x in re.findall(r'"unit_id":\s*(\d+)', unit_out)[:200]]
            if ids and ids != sorted(ids):
                r.fail("unit_list 未按 unit_id 升序排序")
                return self.finish_test(r, t0)
            size = int(self.sh("stat", "-c", "%s", target, check=False))
            log = self.sh("logcat", "-d", "-t", "1500", check=False)
            if "ExceptionInInitializerError" in log:
                r.fail("logcat 中出现 ExceptionInInitializerError")
                return self.finish_test(r, t0)
            r.detail = f"{Path(target).name} ({size} B, 前 {len(ids)} 个 unit_id 升序, 保留 session_key, 无 access_token/google_id, 聚合文件已脱敏)"
            # 验证成功提示与按钮恢复（游戏在前台，先拉回主界面触发 onResume 补弹）
            # 成功 Snackbar 只显示 LENGTH_LONG 约 2.7 秒，需高频轮询；补弹后若已消失可看日志确认
            success_shown = False
            try:
                success_shown = self.wait_text("抓取成功", 6)
            except RuntimeError:
                pass
            if not success_shown:
                self.ensure_main_foreground()
                try:
                    self.go_capture_tab(timeout=15)
                    success_shown = self.wait_text("抓取成功", 6)
                except RuntimeError:
                    pass
                if not success_shown:
                    log2 = self.cmd("logcat", "-d", "-t", "3000", check=False)
                    if "抓取成功提示已展示" not in log2:
                        r.fail("未弹出「抓取成功」提示")
        except Exception as e:
            r.fail(str(e))
        self.finish_test(r, t0)

    def test_export_history_share(self):
        r, t0 = self.start_test("导出文件历史列表与分享")
        try:
            self.ensure_main_foreground()
            self.go_capture_tab(timeout=30)
            if not self.wait_text("导出文件历史", 8):
                r.fail("抓取页未显示「导出文件历史」")
                return self.finish_test(r, t0)
            files = self.cmd("shell",
                             'find /sdcard/Download/SWUpdater/capture -maxdepth 1 -name "*.json"',
                             check=False).splitlines()
            exports = [Path(f.strip()).name for f in files
                       if f.strip() and not Path(f.strip()).name.startswith("capture_")]
            if not exports:
                r.fail("导出目录无可分享文件")
                return self.finish_test(r, t0)
            self.cmd("logcat", "-c", check=False)
            self.tap_text("分享", timeout=10)
            shown = False
            for _ in range(14):
                log = self.sh("logcat", "-d", "-t", "400", check=False)
                focus = self.sh("dumpsys", "window", check=False)
                if ("已打开分享:" in log or "ResolverActivity" in focus or "Chooser" in focus):
                    shown = True
                    break
                time.sleep(0.5)
            self.sh("input", "keyevent", "KEYCODE_BACK", check=False)
            if not shown:
                r.fail("点击分享后未打开系统分享面板")
                return self.finish_test(r, t0)
            r.detail = f"历史列表已显示 {len(exports)} 个导出文件，点击分享成功唤起系统分享"
        except Exception as e:
            r.fail(str(e))
        self.finish_test(r, t0)

    def test_capture_exception_branches(self):
        r, t0 = self.start_test("异常分支：代理端口占用与 Android 版本门禁")
        try:
            sdk = self.sh("getprop", "ro.build.version.sdk", check=False).strip()
            self.ensure_main_foreground()
            self.go_capture_tab(timeout=30)
            texts = " ".join(self.texts())
            if 24 <= int(sdk or 0) <= 33:
                if "APEX" in texts:
                    r.fail("Android 7-13 设备错误显示了 APEX 不支持提示")
                    return self.finish_test(r, t0)
                if not self.find("开始抓取"):
                    r.fail("正常版本下「开始抓取」按钮不可用")
                    return self.finish_test(r, t0)
            else:
                if "APEX" not in texts or self.find("开始抓取"):
                    r.fail("Android 14+ 设备未禁用抓取或未提示 APEX 不支持")
                    return self.finish_test(r, t0)
                r.detail = f"API {sdk} 版本门禁正确拦截"
                return self.finish_test(r, t0)

            # 占用代理端口模拟启动失败，验证提示与按钮恢复
            self.sh("am", "force-stop", PKG, check=False)
            self.cmd("logcat", "-c", check=False)
            self.sh("su", "-c", "nc -l -p 8080 127.0.0.1 >/dev/null 2>&1 </dev/null &",
                    check=False, timeout=8)
            time.sleep(1)
            try:
                self.launch(PKG)
                self.ensure_main_foreground()
                self.go_capture_tab(timeout=30)
                self.tap_text("开始抓取", timeout=10)
                ok = self.wait_text("代理服务器启动失败", 6)
                log = self.sh("logcat", "-d", "-t", "3000", check=False)
                if not ok and "CaptureService: 代理服务器启动失败" not in log:
                    r.fail("端口被占用时未提示启动失败")
                    return self.finish_test(r, t0)
                if not self.wait_text("开始抓取", 10):
                    r.fail("启动失败后「开始抓取」按钮未恢复")
                    return self.finish_test(r, t0)
                # 失败时不应拉起游戏
                foreground = self.sh("dumpsys", "window", check=False)
                if "com.com2us.smon" in foreground:
                    r.fail("启动失败后仍错误拉起了游戏")
                    return self.finish_test(r, t0)
            finally:
                self.sh("su", "-c", "pkill -x nc 2>/dev/null || true", check=False)
            r.detail = f"API {sdk} 门禁正常；8080 被占用时提示启动失败并恢复按钮"
        except Exception as e:
            r.fail(str(e))
        self.finish_test(r, t0)

    def test_release(self):
        r, t0 = self.start_test("线上 Release 与更新接口")
        try:
            req = urllib.request.Request(RELEASE_API, headers={"User-Agent": "SWUpdater-Regression"})
            with urllib.request.urlopen(req, timeout=15) as resp:
                data = json.loads(resp.read().decode("utf-8"))
            tag = data.get("tag_name", "")
            assets = [a["name"] for a in data.get("assets", [])]
            if "app-release.apk" not in assets:
                r.fail(f"Release {tag} 缺少 app-release.apk 资产")
            else:
                r.detail = f"latest={tag}, assets={assets}"
        except Exception as e:
            r.fail(f"更新接口请求失败: {e}")
        self.finish_test(r, t0)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default="192.168.0.230:5555")
    ap.add_argument("--apk", default=None)
    ap.add_argument("--reinstall", action="store_true")
    ap.add_argument("--quick", action="store_true", help="跳过完整抓取流程")
    ap.add_argument("--capture", action="store_true", help="只跑抓取链路")
    ap.add_argument("--no-release", action="store_true")
    args = ap.parse_args()

    runner = Runner(args.serial, apk=args.apk, reinstall=args.reinstall)
    results = runner.run(quick=args.quick, capture_only=args.capture, check_release=not args.no_release)
    print("\n" + "=" * 64)
    print("SWUpdater 真机回归测试结果")
    print("=" * 64)
    for r in results:
        mark = "PASS" if r.status == "PASS" else "FAIL"
        print(f"[{mark}] {r.name} ({r.duration}s)  {r.error or r.detail}")
        if r.status == "FAIL" and r.detail and r.detail != r.error:
            print(f"       诊断: {r.detail[:600]}")
    failed = [r for r in results if r.status != "PASS"]
    print("-" * 64)
    print(f"总计 {len(results)} 项，通过 {len(results) - len(failed)}，失败 {len(failed)}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
