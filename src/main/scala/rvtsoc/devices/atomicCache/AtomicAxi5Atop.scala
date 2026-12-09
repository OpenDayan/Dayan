/*
 * Copyright (c) 2026 Institute of Computing Technology, Chinese Academy of Sciences
 * SPDX-License-Identifier: MulanPSL-2.0
 *
 * Dayan is licensed under the Mulan PSL v2.
 * You can use this software according to the terms and conditions of the Mulan PSL v2.
 * You may obtain a copy of Mulan PSL v2 at:
 *
 *     http://license.coscl.org.cn/MulanPSL2
 *
 * THIS SOFTWARE IS PROVIDED ON AN "AS IS" BASIS, WITHOUT WARRANTIES OF ANY KIND,
 * EITHER EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO NON-INFRINGEMENT,
 * MERCHANTABILITY OR FIT FOR A PARTICULAR PURPOSE.
 * See the Mulan PSL v2 for more details.
 */

package dayan.rvtsoc.devices.atomicCache

import chisel3._

object AtomicAxi5Atop {
  def NON_ATOMIC: UInt = "b000000".U(6.W)
  def SWAP: UInt = "b110000".U(6.W)
  def COMPARE: UInt = "b110001".U(6.W)

  def isAtomicStore(atop: UInt): Bool = atop(5, 4) === "b01".U
  def isAtomicLoad(atop: UInt): Bool = atop(5, 4) === "b10".U
  def isSwap(atop: UInt): Bool = atop === SWAP
  def isCompare(atop: UInt): Bool = atop === COMPARE
  def isLittleEndian(atop: UInt): Bool = !atop(3)

  def isSupportedAtomicLoad(atop: UInt): Bool = {
    // Clear, Xor, and Set (opcodes 001 through 011) ignore AWATOP[3].
    val bitwise = !atop(2) && atop(1, 0).orR
    isAtomicLoad(atop) && (isLittleEndian(atop) || bitwise)
  }
}
