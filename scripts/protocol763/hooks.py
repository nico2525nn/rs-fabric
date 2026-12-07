"""The points where one fixture steers the client, instead of patching module globals."""

from collections.abc import Callable
from dataclasses import dataclass

from protocol763.packets import BlockPos, Vec3
from protocol763.view import SelectTarget, View, adjacent_block_after_target, select_target
from protocol763.wire import Connection


def _nothing(_conn: Connection, _target: BlockPos, _spawn: Vec3) -> None:
    pass


@dataclass(frozen=True)
class Hooks:
    select_target: SelectTarget = select_target
    adjacent_block: Callable[[View, BlockPos], BlockPos] = adjacent_block_after_target
    before_break: Callable[[Connection, BlockPos, Vec3], None] = _nothing
