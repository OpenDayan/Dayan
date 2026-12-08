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

package dayan.rvtsoc.devices.simpleAtomicCache

import chisel3._
import chisel3.util._

import xs.infra.axi.AxiParams

import dayan.rvtsoc.devices.atomicCache.AtomicCacheTopIO

case class AtomicCacheParams(
    lineBytes: Int = 64,
    setCount: Int = 256,
    ways: Int = 2,
    cacheWindowBase: BigInt = 0,
    backingMemoryBase: BigInt = 0,
    outstandingRequests: Int = 4,
    cacheWindowSize: BigInt = 0
) {
  require(
    lineBytes >= 16 && isPow2(lineBytes),
    "lineBytes must be a power of two and at least 16"
  )
  require(
    setCount >= 2 && isPow2(setCount),
    "setCount must be a power of two and at least two"
  )
  require(
    ways >= 2 && isPow2(ways),
    "ways/BANKS must be a power of two and at least two"
  )
  require(
    (lineBytes / 8) % ways == 0,
    "line words must divide evenly across BANKS"
  )
  require(cacheWindowBase >= 0, "cacheWindowBase must be non-negative")
  require(cacheWindowSize >= 0, "cacheWindowSize must be non-negative")
  require(backingMemoryBase >= 0, "backingMemoryBase must be non-negative")
  require(
    outstandingRequests >= 2 && isPow2(outstandingRequests),
    "outstandingRequests must be a power of two and at least two"
  )
  require(
    cacheWindowBase % lineBytes == 0,
    "cacheWindowBase must be line aligned"
  )
  require(
    backingMemoryBase % lineBytes == 0,
    "backingMemoryBase must be line aligned"
  )

  val lineOffsetBits: Int = log2Ceil(lineBytes)
  val setIndexBits: Int = log2Ceil(setCount)
  val lineWords: Int = lineBytes / 8
  val cacheCapacityBytes: BigInt = BigInt(lineBytes) * setCount * ways
  val cacheWindowBytes: BigInt =
    if (cacheWindowSize == 0) cacheCapacityBytes else cacheWindowSize
  require(
    cacheWindowBytes % lineBytes == 0,
    "cacheWindowSize must contain a whole number of cache lines"
  )
  require(
    (cacheWindowBytes / lineBytes).isValidInt,
    "cacheWindowSize contains too many lines"
  )
  val cacheWindowLineCount: Int = (cacheWindowBytes / lineBytes).toInt
}

case class AtomicCacheProtocolParams(addressBits: Int, sizeBits: Int) {
  require(addressBits > 0)
  require(sizeBits > 0)
}

object AtomicCacheOperation extends ChiselEnum {
  val Read, Write = Value
  val Add, Clear, ExclusiveOr, Set = Value
  val SignedMax, SignedMin, UnsignedMax, UnsignedMin = Value
  val Swap, CompareAndSwap, Flush = Value
}

object AtomicCacheCompletion extends ChiselEnum {
  val Success, SlaveError = Value
}

/** One complete operation sent from the frontend to the backend.
  *
  * `data` is the write value or atomic operand. For compare-and-swap it is the
  * replacement value. `compareData` is used only by compare-and-swap. Both are
  * right-aligned and `size` is log2 of the operand byte count.
  */
class AtomicCacheCommand(params: AtomicCacheProtocolParams) extends Bundle {
  val address = UInt(params.addressBits.W)
  val operation = AtomicCacheOperation()
  val size = UInt(params.sizeBits.W)
  val data = UInt(64.W)
  val compareData = UInt(64.W)
}

/** Exactly one response is returned for every accepted command. */
class AtomicCacheResponse extends Bundle {
  val data = UInt(64.W)
  val completion = AtomicCacheCompletion()
}

/** Ordered request/response protocol without transaction IDs or split data. */
class AtomicCacheFrontendBackendIO(params: AtomicCacheProtocolParams)
    extends Bundle {
  val command = Decoupled(new AtomicCacheCommand(params))
  val response = Flipped(Decoupled(new AtomicCacheResponse))
}

class AtomicCacheTop(
    frontendAxiParams: AxiParams,
    memoryAxiParams: AxiParams,
    cacheParams: AtomicCacheParams = AtomicCacheParams()
) extends Module {
  require(
    frontendAxiParams.dataBits >= 128,
    "atomic frontend dataBits must be at least 128"
  )
  require(
    frontendAxiParams.atopBits >= 6,
    "AXI AWATOP must contain at least six bits"
  )
  require(
    memoryAxiParams.addrBits >= frontendAxiParams.addrBits,
    "memory AXI address width must cover frontend addresses"
  )

  private val protocolParams = AtomicCacheProtocolParams(
    addressBits = frontendAxiParams.addrBits,
    sizeBits = frontendAxiParams.sizeBits
  )
  private val responseRouteDepth = cacheParams.outstandingRequests

  val io = IO(
    new AtomicCacheTopIO(
      frontendAxiParams,
      memoryAxiParams,
      frontendAxiParams.addrBits
    )
  )

  val frontend = Module(
    new AtomicCacheFrontend(frontendAxiParams, protocolParams, cacheParams)
  )
  val config = Module(new AtomicCacheConfig(protocolParams, cacheParams))
  val backend = Module(
    new AtomicCacheBackend(protocolParams, cacheParams, memoryAxiParams)
  )

  frontend.io.s_axi <> io.s_axi
  frontend.io.baseAddress := config.io.baseAddress
  frontend.io.quiesce := config.io.quiesce

  config.io.control.request.valid := io.control.request.valid
  config.io.control.request.bits := io.control.request.bits
  io.control.request.ready := config.io.control.request.ready
  io.control.completion := config.io.control.completion
  io.control.busy := config.io.control.busy
  io.control.activeBackingBase := config.io.control.activeBackingBase

  // Config has fixed priority over Frontend. The route entry is allocated atomically with
  // every backend command so the ordered response can return to its owner.
  private val commandArbiter = Module(
    new Arbiter(new AtomicCacheCommand(protocolParams), 2)
  )
  commandArbiter.io.in(0) <> config.io.backend.command
  commandArbiter.io.in(1) <> frontend.io.backend.command

  private val responseRoute = Module(
    new Queue(Bool(), responseRouteDepth)
  )
  private val selectedCommand = commandArbiter.io.out
  private val selectedConfig = commandArbiter.io.chosen === 0.U

  backend.io.frontend.command.valid :=
    selectedCommand.valid && responseRoute.io.enq.ready
  backend.io.frontend.command.bits := selectedCommand.bits
  responseRoute.io.enq.valid :=
    selectedCommand.valid && backend.io.frontend.command.ready
  responseRoute.io.enq.bits := selectedConfig
  selectedCommand.ready :=
    backend.io.frontend.command.ready && responseRoute.io.enq.ready

  private val responseForConfig = responseRoute.io.deq.bits
  config.io.backend.response.valid :=
    backend.io.frontend.response.valid &&
      responseRoute.io.deq.valid &&
      responseForConfig
  config.io.backend.response.bits := backend.io.frontend.response.bits
  frontend.io.backend.response.valid :=
    backend.io.frontend.response.valid &&
      responseRoute.io.deq.valid &&
      !responseForConfig
  frontend.io.backend.response.bits := backend.io.frontend.response.bits
  private val selectedResponseReady = Mux(
    responseForConfig,
    config.io.backend.response.ready,
    frontend.io.backend.response.ready
  )
  backend.io.frontend.response.ready :=
    responseRoute.io.deq.valid && selectedResponseReady
  responseRoute.io.deq.ready :=
    backend.io.frontend.response.valid && selectedResponseReady

  when(backend.io.frontend.response.valid) {
    assert(
      responseRoute.io.deq.valid,
      "backend response must have a route entry"
    )
  }

  config.io.drainDone :=
    frontend.io.idle && backend.io.idle && !responseRoute.io.deq.valid
  io.m_axi <> backend.io.m_axi
}
