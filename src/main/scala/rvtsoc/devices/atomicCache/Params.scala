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

case class AtomicCacheMemoryMapParams(
  cacheWindowBase: BigInt = 0,
  cacheWindowSize: BigInt = 0,
  controlBase: BigInt = 0,
  controlSize: BigInt = 4096,
  backingRegionBase: BigInt = 0,
  backingRegionSize: BigInt = 0,
  defaultBackingBase: BigInt = 0
) {
  require(cacheWindowBase >= 0, "AtomicCache cache window base must be non-negative")
  require(cacheWindowSize >= 0, "AtomicCache cache window size must be non-negative")
  require(controlBase >= 0, "AtomicCache control base must be non-negative")
  require(
    controlSize > 0 && (controlSize & (controlSize - 1)) == 0,
    "AtomicCache control size must be a positive power of two"
  )
  require(
    (controlBase & (controlSize - 1)) == 0,
    "AtomicCache control base must be aligned to the control size"
  )
  require(backingRegionBase >= 0, "AtomicCache backing region base must be non-negative")
  require(backingRegionSize >= 0, "AtomicCache backing region size must be non-negative")
  require(defaultBackingBase >= 0, "AtomicCache default backing base must be non-negative")

  val backingRegionEnd: BigInt = backingRegionBase + backingRegionSize
}

case class Params(
  addrWidth: Int = 48,
  idWidth: Int = 6,
  lineSize: Int = 64,
  numLines: Int = 256,
  ways: Int = 2,
  memoryMap: AtomicCacheMemoryMapParams = AtomicCacheMemoryMapParams()
) {
  require(
    addrWidth > 0 && addrWidth <= 64,
    "AtomicCache control register requires an address width between 1 and 64 bits"
  )
  private val addressLimit = BigInt(1) << addrWidth
  require(
    memoryMap.cacheWindowBase + memoryMap.cacheWindowSize <= addressLimit,
    "AtomicCache cache window must fit the configured address width"
  )
  require(
    memoryMap.controlBase + memoryMap.controlSize <= addressLimit,
    "AtomicCache control page must fit the configured address width"
  )
  require(
    memoryMap.backingRegionEnd <= addressLimit,
    "AtomicCache backing region must fit the configured address width"
  )
  require(
    memoryMap.cacheWindowBase % lineSize == 0,
    "AtomicCache cache window base must be cache-line aligned"
  )
  require(
    memoryMap.defaultBackingBase % lineSize == 0,
    "AtomicCache default backing base must be cache-line aligned"
  )
  require(
    memoryMap.defaultBackingBase >= memoryMap.backingRegionBase,
    "AtomicCache default backing base must not precede the backing region"
  )
  require(
    memoryMap.defaultBackingBase + memoryMap.cacheWindowSize <= memoryMap.backingRegionEnd,
    "AtomicCache default backing window must fit the backing region"
  )

  val log2LineSize = log2Ceil(lineSize)
  val log2NumLines = log2Ceil(numLines)
  val log2Ways = log2Ceil(ways)

  def wordOffset(addr: UInt): UInt =
    addr(log2LineSize - 1, 3)

  def setIndex(addr: UInt): UInt =
    addr(log2NumLines + log2LineSize - 1, log2LineSize)

  def wordIndex(addr: UInt): UInt =
    setIndex(addr) ## wordOffset(addr)

  def tag(addr: UInt): UInt =
    addr(addrWidth - 1, log2NumLines + log2LineSize)

  def blockAlignedAddr(addr: UInt): UInt =
    (addr >> log2LineSize) << log2LineSize
}
