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

import dayan.rvtsoc.devices.atomicCache.{
  AtomicCacheControlIO,
  AtomicCacheControlOperation
}

private object AtomicCacheConfigState extends ChiselEnum {
  val idle, draining, issuing, waiting = Value
}

/** Runtime backing-base ownership and whole-cache flush sequencer.
  *
  * A Flush command names a set. The backend examines every way in that set, so
  * walking each set once is sufficient to flush the whole cache.
  */
class AtomicCacheConfig(
    protocolParams: AtomicCacheProtocolParams,
    cacheParams: AtomicCacheParams
) extends Module {
  private val setCount = cacheParams.setCount
  private val setIndexBits = math.max(1, log2Ceil(setCount))
  private val outstandingBits = log2Ceil(setCount + 1)
  private val addressLimit = BigInt(1) << protocolParams.addressBits

  require(setCount > 0)
  require(
    cacheParams.backingMemoryBase + cacheParams.cacheWindowBytes <= addressLimit,
    "initial backing window must fit the backend address width"
  )

  val io = IO(new Bundle {
    val control = new AtomicCacheControlIO(protocolParams.addressBits)
    val backend = new AtomicCacheFrontendBackendIO(protocolParams)
    val drainDone = Input(Bool())
    val baseAddress = Output(UInt(protocolParams.addressBits.W))
    val quiesce = Output(Bool())
    val idle = Output(Bool())
  })

  import AtomicCacheConfigState._

  private val state = RegInit(idle)
  private val activeBase = RegInit(
    cacheParams.backingMemoryBase.U(protocolParams.addressBits.W)
  )
  private val pendingBase = Reg(UInt(protocolParams.addressBits.W))
  private val updatesBase = Reg(Bool())
  private val setIndex = Reg(UInt(setIndexBits.W))
  private val outstanding = Reg(UInt(outstandingBits.W))
  private val responseError = Reg(Bool())

  io.control.request.ready := state === idle
  io.control.completion.valid := false.B
  io.control.completion.bits.writebackError := false.B
  io.control.busy := state =/= idle
  io.control.activeBackingBase := activeBase
  io.baseAddress := activeBase
  io.quiesce := state =/= idle
  io.idle := state === idle

  private val flushAddress = (
    activeBase +& (setIndex << cacheParams.lineOffsetBits)
  )(protocolParams.addressBits - 1, 0)

  io.backend.command.valid := state === issuing
  io.backend.command.bits.address := flushAddress
  io.backend.command.bits.operation := AtomicCacheOperation.Flush
  io.backend.command.bits.size := 0.U
  io.backend.command.bits.data := DontCare
  io.backend.command.bits.compareData := DontCare
  io.backend.response.ready :=
    state.isOneOf(issuing, waiting) && outstanding =/= 0.U

  private val commandFire = io.backend.command.fire
  private val responseFire = io.backend.response.fire
  private val currentResponseError =
    io.backend.response.bits.completion =/= AtomicCacheCompletion.Success

  when(io.control.request.fire) {
    val updateBase =
      io.control.request.bits.operation === AtomicCacheControlOperation.UpdateBackingBase
    val requestedBase = io.control.request.bits.backingBase
    val requestedWindowEnd = requestedBase +& cacheParams.cacheWindowBytes.U

    when(updateBase) {
      assert(
        requestedBase(cacheParams.lineOffsetBits - 1, 0) === 0.U,
        "AtomicCache backing base must be cache-line aligned"
      )
      assert(
        requestedWindowEnd <= addressLimit.U,
        "AtomicCache backing window must fit the backend address width"
      )
    }

    when(updateBase && requestedBase === activeBase) {
      io.control.completion.valid := true.B
    }.otherwise {
      pendingBase := requestedBase
      updatesBase := updateBase
      setIndex := 0.U
      outstanding := 0.U
      responseError := false.B
      state := draining
    }
  }

  when(state === draining && io.drainDone) {
    state := issuing
  }

  when(commandFire) {
    when(setIndex === (setCount - 1).U) {
      state := waiting
    }.otherwise {
      setIndex := setIndex + 1.U
    }
  }

  when(responseFire && currentResponseError) {
    responseError := true.B
  }

  switch(Cat(commandFire, responseFire)) {
    is("b10".U) { outstanding := outstanding + 1.U }
    is("b01".U) { outstanding := outstanding - 1.U }
  }

  when(state === waiting && responseFire && outstanding === 1.U) {
    val flushFailed = responseError || currentResponseError
    when(updatesBase && !flushFailed) {
      activeBase := pendingBase
    }
    io.control.completion.valid := true.B
    io.control.completion.bits.writebackError := flushFailed
    state := idle
  }
}
