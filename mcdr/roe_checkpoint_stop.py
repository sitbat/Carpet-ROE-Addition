"""Connect the three MCDR graceful server commands to Carpet ROE's checkpoint stop."""

import inspect
import json
import re
import uuid
from dataclasses import dataclass
from queue import Full
from threading import Lock, Timer
from time import monotonic
from typing import Optional

from mcdreforged.api.all import CommandSource, Info, InfoFilter, MCDRPluginEvents, PluginServerInterface
from mcdreforged.constants import core_constant
from mcdreforged.handler.impl.vanilla_handler import VanillaHandler
from mcdreforged.mcdr_state import ServerState
from mcdreforged.plugin.builtin.mcdr.commands.server_command import ServerCommand


PLUGIN_METADATA = {
    "id": "roe_checkpoint_stop",
    "version": "0.1.0",
    "name": "Carpet ROE Checkpoint Stop",
    "description": "Checkpoint-aware MCDR stop, restart and stop_exit for Carpet ROE Addition",
}

SUPPORTED_MCDR = {"2.15.7", "2.16.2"}
ACTIONS = ("stop", "restart", "stop_exit")
PROBE_TIMEOUT_SECONDS = 5
RECEIPT_TIMEOUT_SECONDS = 30
RECEIPT = re.compile(
    r"\[\d\d:\d\d:\d\d\] \[Server thread/INFO\]: CARPET_ROE_CHECKPOINT_MCDR_V1 (\{.{1,2048}\})"
)


@dataclass
class StopRequest:
    probe_id: str
    action: str
    pid: int
    source: CommandSource
    probe_deadline: float
    warning: Optional[Timer] = None
    advance_queued: bool = False
    stop_id: Optional[str] = None
    decision: Optional[str] = None


def _only_literal(nodes, literal):
    matches = [node for node in nodes if getattr(node, "literals", None) == {literal}]
    if len(matches) != 1:
        raise RuntimeError(f"Expected exactly one MCDR command node for {literal!r}")
    return matches[0]


def _builtin_stop_callbacks(server):
    # MCDR provides no API for decorating its registered built-in leaf callbacks.
    # Leave the permission guards, parsing, other commands and plugin APIs in place.
    builtin = server._plugin_manager.get_plugin_from_id(core_constant.PACKAGE_NAME)
    roots = [entry.node for entry in builtin.plugin_registry._command_roots if entry.plugin is builtin]
    main = _only_literal(roots, "!!MCDR")
    control = _only_literal(main.get_children(), "server")
    command, = (item for item in builtin.main_sub_commands if type(item) is ServerCommand)
    callbacks = {}
    for action in ACTIONS:
        node = _only_literal(control.get_children(), action)
        callback = node._callback
        expected_method = getattr(command.server_interface, action)
        if (
            not inspect.isfunction(callback)
            or callback.__module__ != ServerCommand.__module__
            or callback.__qualname__ != "ServerCommand.get_command_node.<locals>.<lambda>"
            or tuple(inspect.signature(callback).parameters) != ("src", "ctx", "f", "fn")
            or callback.__defaults__ != (expected_method, action)
        ):
            raise RuntimeError(f"Unexpected original MCDR callback for {action!r}")
        callbacks[action] = (node, callback)
    return command, callbacks


class CheckpointStops(InfoFilter):
    def __init__(self, server: PluginServerInterface):
        self.server = server
        self.logger = server.logger
        self.core = server._mcdr_server
        self.builtin, self.original_callbacks = _builtin_stop_callbacks(server)
        self.installed = []
        self.lock = Lock()
        self.active = True
        self.pending: Optional[StopRequest] = None

    def install(self):
        for action, (node, original) in self.original_callbacks.items():
            replacement = self.callback(action, original)
            node.runs(replacement)
            self.installed.append((node, original, replacement))

    def uninstall(self):
        with self.lock:
            self.active = False
            request = self.take_pending()
        for node, original, replacement in self.installed:
            if node._callback is replacement:
                node.runs(original)
        if request is not None and request.stop_id is None:
            self.logger.warning("Checkpoint %s canceled before sending stop: the plugin was unloaded.", request.action)
        elif request is not None:
            self.logger.warning(
                "Checkpoint %s MCDR task dropped during unload. Java may still process the request.",
                request.action,
            )

    def take_pending(self):
        """Remove the current request while holding the lock."""
        request = self.pending
        self.pending = None
        if request is not None and request.warning is not None:
            request.warning.cancel()
        return request

    def callback(self, action, original):
        def run(source, context):
            if not self.begin(action, source):
                return original(source, context)

        return run

    def handles_minecraft(self):
        handler = self.core.server_handler_manager.get_current_handler()
        return isinstance(handler, VanillaHandler) and handler.get_stop_command() == "stop"

    def begin(self, action, source):
        supported_handler = self.handles_minecraft()
        problem = None
        with self.lock:
            if not self.active or not self.core.is_server_running():
                return False
            pid = self.server.get_server_pid()
            if self.pending is not None:
                problem = f"Checkpoint {self.pending.action} already pending. Ignored {action}."
            elif not supported_handler:
                return False
            elif self.builtin.restart_thread is not None:
                problem = "An MCDR restart from before the plugin loaded is already pending."
            elif not self.core.server_in_state(ServerState.RUNNING) or pid is None:
                problem = f"Checkpoint {action} unavailable while the server is stopping."
            else:
                request = StopRequest(uuid.uuid4().hex, action, pid, source, monotonic() + PROBE_TIMEOUT_SECONDS)
                request.warning = Timer(PROBE_TIMEOUT_SECONDS, self.expire_probe, args=(request,))
                request.warning.daemon = True
                self.pending = request
                request.warning.start()
        if problem is not None:
            source.reply(problem)
            return True

        self.logger.info("Checkpoint %s requested. Probing Minecraft's checkpoint stop protocol.", action)
        try:
            self.server.execute(f"checkpointRestart mcdrProbe {request.probe_id}")
        except Exception:
            self.cancel_probe(request, "the Minecraft capability probe could not be written to stdin.")
        return True

    def expire_probe(self, request):
        self.cancel_probe(
            request,
            f"no valid capability reply within {PROBE_TIMEOUT_SECONDS} seconds. "
            "Verify Minecraft is responsive and is running a matching Carpet ROE Addition JAR with checkpoint-stop protocol support.",
        )

    def cancel_probe(self, request, reason):
        with self.lock:
            if self.pending is not request or request.stop_id is not None:
                return
            self.take_pending()
        self.report_failure(request, f"Checkpoint {request.action} canceled before sending stop: {reason}")

    def accept_probe(self, probe_id):
        with self.lock:
            request = self.pending
            if (
                request is None
                or probe_id != request.probe_id
                or request.advance_queued
                or self.server.get_server_pid() != request.pid
                or monotonic() >= request.probe_deadline
            ):
                return
            request.advance_queued = True
        try:
            self.core.task_executor.submit(lambda: self.send_stop(request), raise_if_full=True, need_future=False)
        except Full:
            self.cancel_probe(request, "the MCDR task queue is full.")

    def send_stop(self, request):
        supported_handler = self.handles_minecraft()
        with self.lock:
            if self.pending is not request or request.stop_id is not None or monotonic() >= request.probe_deadline:
                return
            can_send = (
                supported_handler
                and self.core.server_in_state(ServerState.RUNNING)
                and self.server.get_server_pid() == request.pid
            )
            if can_send:
                request.warning.cancel()
                request.stop_id = uuid.uuid4().hex
                request.warning = Timer(RECEIPT_TIMEOUT_SECONDS, self.warn_timeout, args=(request,))
                request.warning.daemon = True
                request.warning.start()
        if not can_send:
            self.cancel_probe(request, "the Minecraft process or handler changed during the probe.")
            return

        self.logger.info("Checkpoint %s capability confirmed. Waiting for Minecraft's stop decision.", request.action)
        try:
            # Server starts also go through this executor, so a new server cannot take this request.
            self.server.execute(f"checkpointRestart mcdrStop {request.stop_id}")
        except Exception:
            # A failed write can be partial. Keep the request and accept a late receipt.
            self.logger.exception("Checkpoint %s result unknown after a server stdin write error", request.action)

    def warn_timeout(self, request):
        with self.lock:
            if self.pending is not request or request.decision is not None:
                return
            self.logger.warning(
                "Checkpoint %s result unknown after %s seconds. Still waiting for Minecraft's decision.",
                request.action,
                RECEIPT_TIMEOUT_SECONDS,
            )

    def filter_server_info(self, info: Info):
        # Run before EOF can dispatch SERVER_STOP, without blocking on a command,
        # log-reactor task, or process wait. All original info still reaches MCDR.
        if not info.is_from_server or info.is_player or info.logging_level != "INFO":
            return
        match = RECEIPT.fullmatch(info.raw_content)
        if match is None:
            return
        try:
            receipt = json.loads(match.group(1))
        except (ValueError, RecursionError):
            return
        if (
            type(receipt) is not dict
            or receipt.keys() != {"id", "status", "reason"}
            or not isinstance(receipt["id"], str)
            or not isinstance(receipt["reason"], str)
            or receipt["status"] not in ("ready", "closing", "vanilla", "rejected")
        ):
            return
        status = receipt["status"]
        if status == "ready":
            self.accept_probe(receipt["id"])
            return
        with self.lock:
            request = self.pending
            if (
                request is None
                or receipt["id"] != request.stop_id
                or self.server.get_server_pid() != request.pid
                or request.decision is not None
            ):
                return
            if status == "rejected":
                self.take_pending()
            elif self.core.server_in_state(ServerState.RUNNING):
                request.decision = status
                request.warning.cancel()
            else:
                # Another MCDR path (e.g. kill or interrupt) already owns the stop.
                self.take_pending()
                return
        if status == "rejected":
            reason = " ".join(receipt["reason"].splitlines())
            self.report_failure(request, f"Checkpoint {request.action} rejected: {reason}")
        else:
            # On the main reader thread, EOF cannot be handled until this callback returns.
            self.core.set_server_state(ServerState.STOPPING)

    def report_failure(self, request, message):
        self.logger.warning(message)
        if request.source.is_console:
            return

        def reply():
            if self.server.get_server_pid() == request.pid:
                request.source.reply(message)

        try:
            self.core.task_executor.submit(reply, raise_if_full=True, need_future=False)
        except Full:
            # The console and MCDR log already contain the decision and reason.
            pass

    def on_server_stop(self, _server, return_code):
        with self.lock:
            request = self.take_pending()
        if request is None:
            return
        if request.stop_id is None:
            self.logger.warning("Checkpoint %s canceled before sending stop: server exited during the probe (code %s).",
                                request.action, return_code)
            return
        if return_code != 0 or self.core.is_interrupt():
            self.logger.warning("Checkpoint %s ended on server exit (code %s).", request.action, return_code)
            return
        if request.decision is None:
            self.logger.warning("Checkpoint %s ended without a matching close receipt.", request.action)
            return
        if self.server.is_server_running():
            self.logger.warning("Checkpoint %s ended after another MCDR task started a server.", request.action)
            return

        self.server.set_exit_after_stop_flag(request.action == "stop_exit")
        if request.action == "restart" and not self.server.start():
            self.logger.error("Checkpoint restart shut down Minecraft, but MCDR could not start it again.")
            return
        self.logger.info("Checkpoint %s completed (%s).", request.action, request.decision)


controller = None


def on_load(server: PluginServerInterface, _old):
    global controller
    if core_constant.VERSION not in SUPPORTED_MCDR:
        server.logger.error("Checkpoint stop is disabled for MCDR %s. Supported versions are 2.15.7 and 2.16.2.",
                            core_constant.VERSION)
        return
    try:
        controller = CheckpointStops(server)
        server.register_info_filter(controller)
        # CrashRestart and other ordinary listeners get their normal chance first.
        server.register_event_listener(MCDRPluginEvents.SERVER_STOP, controller.on_server_stop, priority=2000)
        controller.install()
    except Exception:
        if controller is not None:
            controller.uninstall()
            controller = None
        server.logger.exception("Checkpoint stop could not attach to MCDR's built-in server commands.")
        return
    server.logger.info("Checkpoint stop attached to the MCDR stop, restart and stop_exit commands.")


def on_unload(_server: PluginServerInterface):
    global controller
    if controller is not None:
        controller.uninstall()
        controller = None
