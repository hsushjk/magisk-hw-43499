![](docs/images/logo.png)

> **这是特定 magisk 分支。** `magisk-hw-43499` 将 Magisk 适配于华为临时root。守护进程路径替换了 `magiskinit`。

- 由于直接启动/刷入zygisk和xp框架会导致 panic，本分支合并了可选启用的 zygisk 和 Xposed。
- 在构建之前，请阅读 [FORK.md](FORK.md)。此分支非官方版本，与 topjohnwu/Magisk 毫无关联——请勿向原项目（上游）报告问题。
- 示例 root 工具在[wlz-an00-43499](https://github.com/hsushjk/wlz-an00-43499) ，适用于Nova6 5G

## 致谢
- [Magisk](https://github.com/topjohnwu/Magisk)
- [Zygisk-Next](https://github.com/Dr-TSNG/ZygiskNext)
- [Vector](https://github.com/JingMatrix/Vector)

## 许可证

     Magisk, including all git submodules are free software:
    you can redistribute it and/or modify it under the terms of the
    GNU General Public License as published by the Free Software Foundation,
    either version 3 of the License, or (at your option) any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <http://www.gnu.org/licenses/>.
