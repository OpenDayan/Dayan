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
import chisel3.util._

object AtomicCacheControlOperation extends ChiselEnum {
  val Flush, UpdateBackingBase = Value
}

class AtomicCacheControlRequest(addressBits: Int) extends Bundle {
  val operation = AtomicCacheControlOperation()
  val backingBase = UInt(addressBits.W)
}

class AtomicCacheControlCompletion extends Bundle {
  val writebackError = Bool()
}

class AtomicCacheControlIO(addressBits: Int) extends Bundle {
  val request = Flipped(Decoupled(new AtomicCacheControlRequest(addressBits)))
  val completion = Valid(new AtomicCacheControlCompletion)
  val busy = Output(Bool())
  val activeBackingBase = Output(UInt(addressBits.W))
}
