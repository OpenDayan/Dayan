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

import org.chipsalliance.cde.config.Parameters
import org.chipsalliance.diplomacy.lazymodule._

import freechips.rocketchip.diplomacy.AddressSet
import freechips.rocketchip.resources.SimpleDevice
import freechips.rocketchip.regmapper.{RegField, RegFieldDesc, RegFieldGroup, RegWriteFn}
import freechips.rocketchip.tilelink.TLRegisterNode

object AtomicCacheControlRegs {
  val FlushControlStatusOffset = 0x0
  val BackingMemoryBaseOffset = 0x8

  val BusyBit = 0
  val DoneBit = 1
  val WritebackErrorBit = 2
  val CommandErrorBit = 3
}

class AtomicCacheControlRegs(
    params: Params,
    beatBytes: Int
)(implicit p: Parameters)
    extends LazyModule {
  require(beatBytes == 8, "AtomicCache control registers require a 64-bit control bus")
  require(
    params.memoryMap.controlSize >= 16,
    "AtomicCache control page must contain both 64-bit registers"
  )

  private val device =
    new SimpleDevice("atomic-cache-control", Seq("cluster,atomic-cache-control"))

  val node = TLRegisterNode(
    address = Seq(
      AddressSet(params.memoryMap.controlBase, params.memoryMap.controlSize - 1)
    ),
    device = device,
    beatBytes = beatBytes,
    concurrency = 1
  )

  lazy val module = new Impl
  class Impl extends LazyModuleImp(this) {
    import AtomicCacheControlRegs._

    val io = IO(new Bundle {
      val control = Flipped(new AtomicCacheControlIO(params.addrWidth))
    })

    private val requestValid = RegInit(false.B)
    private val requestBits = Reg(new AtomicCacheControlRequest(params.addrWidth))
    private val done = RegInit(false.B)
    private val writebackError = RegInit(false.B)
    private val commandError = RegInit(false.B)

    io.control.request.valid := requestValid
    io.control.request.bits := requestBits
    when(io.control.request.fire) {
      requestValid := false.B
    }

    when(io.control.completion.valid) {
      done := true.B
      writebackError := io.control.completion.bits.writebackError
    }

    private val flushWriteValid = WireDefault(false.B)
    private val flushWriteData = WireDefault(0.U(8.W))
    private val baseByteWriteValid = WireDefault(VecInit(Seq.fill(8)(false.B)))
    private val baseByteWriteData = WireDefault(VecInit(Seq.fill(8)(0.U(8.W))))
    private val requestAvailable = !io.control.busy && !requestValid
    private val flushRequested = flushWriteValid && flushWriteData(0)
    private val baseWriteMask = baseByteWriteValid.asUInt
    private val baseWriteAny = baseWriteMask.orR
    private val baseWriteFull = baseWriteMask.andR
    private val requestedBase64 = baseByteWriteData.asUInt
    private val requestedBase = requestedBase64(params.addrWidth - 1, 0)
    private val highAddressBitsZero =
      if (params.addrWidth < 64) {
        !requestedBase64(63, params.addrWidth).orR
      } else {
        true.B
      }
    private val lineAligned =
      requestedBase(params.log2LineSize - 1, 0) === 0.U
    private val requestedWindowEnd =
      requestedBase64 +& params.memoryMap.cacheWindowSize.U(64.W)
    private val backingRangeValid =
      requestedBase64 >= params.memoryMap.backingRegionBase.U(64.W) &&
        requestedWindowEnd <= params.memoryMap.backingRegionEnd.U(65.W)
    private val baseValueValid =
      highAddressBitsZero && lineAligned && backingRangeValid

    private val acceptFlush = flushRequested && requestAvailable
    private val rejectFlush = flushRequested && !requestAvailable
    private val acceptBase =
      baseWriteAny && baseWriteFull && baseValueValid && requestAvailable
    private val rejectBase =
      baseWriteAny && (!baseWriteFull || !baseValueValid || !requestAvailable)
    private val baseUnchanged = requestedBase === io.control.activeBackingBase

    when(acceptFlush) {
      requestValid := true.B
      requestBits.operation := AtomicCacheControlOperation.Flush
      requestBits.backingBase := io.control.activeBackingBase
      done := false.B
      writebackError := false.B
      commandError := false.B
    }.elsewhen(acceptBase) {
      done := false.B
      writebackError := false.B
      commandError := false.B
      when(baseUnchanged) {
        done := true.B
      }.otherwise {
        requestValid := true.B
        requestBits.operation := AtomicCacheControlOperation.UpdateBackingBase
        requestBits.backingBase := requestedBase
      }
    }.elsewhen(rejectFlush || rejectBase) {
      commandError := true.B
    }

    private val status = Cat(
      0.U(60.W),
      commandError,
      writebackError,
      done,
      io.control.busy || requestValid
    )

    private def byteWriteField(
        readData: UInt,
        writeValid: Bool,
        writeData: UInt,
        desc: RegFieldDesc
    ): RegField =
      RegField(
        8,
        readData,
        RegWriteFn { (valid, data) =>
          writeValid := valid
          writeData := data
          true.B
        },
        desc
      )

    private val flushFields = Seq(
      byteWriteField(
        status(7, 0),
        flushWriteValid,
        flushWriteData,
        RegFieldDesc(
          "flush_ctrl_status",
          "Write bit 0 to request a full writeback-and-invalidate; read busy/done/error status.",
          reset = Some(0),
          volatile = true
        )
      )
    ) ++ Seq.tabulate(7) { byte =>
      RegField.r(
        8,
        status(8 * (byte + 2) - 1, 8 * (byte + 1)),
        RegFieldDesc(
          s"flush_ctrl_status_reserved_$byte",
          "Reserved; reads as zero.",
          reset = Some(0)
        )
      )
    }

    private val baseFields = Seq.tabulate(8) { byte =>
      byteWriteField(
        io.control.activeBackingBase.pad(64)(8 * (byte + 1) - 1, 8 * byte),
        baseByteWriteValid(byte),
        baseByteWriteData(byte),
        RegFieldDesc(
          s"backing_memory_base_$byte",
          "Active backing-memory base byte; all eight bytes must be written together.",
          reset = Some(
            (params.memoryMap.defaultBackingBase >> (8 * byte)) & 0xff
          ),
          volatile = true
        )
      )
    }

    node.regmap(
      FlushControlStatusOffset -> RegFieldGroup(
        "flush-control-status",
        Some("AtomicCache full flush control and status"),
        flushFields
      ),
      BackingMemoryBaseOffset -> RegFieldGroup(
        "backing-memory-base",
        Some("AtomicCache backing-memory base"),
        baseFields
      )
    )
  }
}
