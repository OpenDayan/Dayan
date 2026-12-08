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

package dayan.rvtsoc.subsystem

import chisel3._
import chisel3.util._
import chisel3.experimental.hierarchy.{instantiable, public}

import org.chipsalliance.cde.config.Parameters
import freechips.rocketchip.devices.tilelink.BootROMLocated
import freechips.rocketchip.subsystem.InSubsystem
import freechips.rocketchip.tile.MaxHartIdBits
import xs.infra.axi.{ExtAxiBundle, AxiBundle}
import rvtng.top.{RVTNGTop, TensorInst, TensorResp}
import rvtng.res.{ResourceGlobalMgr, ShareResourcePort}
import rvtng.utils.{RVTGlobalControlStatusRegisters, RVTPerfEvent}
import rvtng.bus.AXI4URAMSwizzleMBS
import xs.utils.sram.SramHelper

import dayan.rvtsoc.blackbox
import dayan.rvtsoc.config.{RvtngParamsKey, WiredrvParamsKey}

class BaseScalarCore(implicit p: Parameters) extends Module {
  val maxHartIdBits = p(MaxHartIdBits)
  val scalarAxip = p(XbarParamsKey).scalarAxip
  val bootromP = p(BootROMLocated(InSubsystem))
  require(bootromP.size == 1)

  val io = IO(new Bundle {
    val hartId = Input(UInt(maxHartIdBits.W))
    val m_axi = new ExtAxiBundle(scalarAxip)
    val mtip = Input(Bool())
    val msip = Input(Bool())
    val meip = Input(Bool())
    val debug = Input(Bool())
    val time = Input(ValidIO(UInt(64.W)))
    val scalarCommit = Output(UInt(2.W))
    val tensorInst = Decoupled(new TensorInst)
    val tensorResp = Flipped(Decoupled(new TensorResp))
  })
}

class BaseRvtngCore(implicit p: Parameters) extends Module {
  val maxHartIdBits = p(MaxHartIdBits)

  val tensorAxip = p(XbarParamsKey).tensorAxip
  val uramAxip = p(XbarParamsKey).uramAxip

  val io = IO(new Bundle {
    val hartId = Input(UInt(maxHartIdBits.W))
    val instReq = Flipped(Decoupled(new TensorInst))
    val instResp = Decoupled(new TensorResp)
    val sharedResource = new ShareResourcePort
    val interrupt = Output(Bool())
    val perf = Output(new RVTPerfEvent)
    val m_axi = new AxiBundle(tensorAxip)
    val s_axi = Flipped(new AxiBundle(uramAxip))
  })
}

class RvtngCore(implicit p: Parameters) extends BaseRvtngCore {

  private val params = p(RvtngParamsKey).get
  require(params.uramParams.uramSize == p(XbarParamsKey).uram_size_per_core)
  require(params.axi4sParms.dataBits == uramAxip.dataBits)
  require(params.dmaParams.dataBits == tensorAxip.dataBits)

  val rvtng = Module(new RVTNGTop(
    params.matParams, params.dmaParams, params.vecParams,
    params.macroParams, params.axi4sParms, params.uramParams, params.config
  ))
  SramHelper.genSramCtrlBundleTop() := DontCare

  rvtng.instReq <> io.instReq
  // Existing Dayan firmware addresses the interrupt registers at unit 0, 0x100..0x122.
  val instWord = io.instReq.bits.instWord
  val tcsrAddress = instWord(22, 13)
  val legacyInterruptTcsr = instWord(31, 23) === 0.U && instWord(6, 0) === "h0b".U &&
    tcsrAddress >= "h100".U && tcsrAddress <= "h122".U
  when(legacyInterruptTcsr) {
    rvtng.instReq.bits.instWord := Cat(instWord(63, 32),
      RVTGlobalControlStatusRegisters.UnitId.U(9.W), tcsrAddress - "h100".U, instWord(12, 0))
  }

  // Dayan firmware uses DIM0 for the inner FlexVec loop; RVTNG uses DIM1.
  val flexVecTcsr = instWord(31, 23) === 3.U && instWord(6, 0) === "h0b".U
  val loopTcsrPairs = (2, 3) +: (0 until 8).map { i =>
    val dim0Stride = 10 + 7 * i
    (dim0Stride, dim0Stride + 1)
  }
  val loopTcsrMap = loopTcsrPairs.flatMap { case (dim0, dim1) =>
    Seq(dim0.U -> dim1.U(10.W), dim1.U -> dim0.U(10.W))
  }
  when(flexVecTcsr) {
    val mappedAddress = MuxLookup(tcsrAddress, tcsrAddress)(loopTcsrMap)
    rvtng.instReq.bits.instWord := Cat(instWord(63, 23), mappedAddress, instWord(12, 0))
  }
  io.instResp <> rvtng.instResp
  io.sharedResource <> rvtng.sharedResource
  io.interrupt := rvtng.interrupt
  io.perf := rvtng.perf

  utils.connectAxi(io.m_axi, rvtng.axi4.head)
  utils.connectAxi(rvtng.axi4s, io.s_axi)
  rvtng.axi4s.ar.bits.user(AXI4URAMSwizzleMBS) := 0.U
  rvtng.axi4s.aw.bits.user(AXI4URAMSwizzleMBS) := 0.U
}

@instantiable
class BaseNpuCore(implicit p: Parameters) extends Module {
  val scalarAxip = p(XbarParamsKey).scalarAxip
  val tensorAxip = p(XbarParamsKey).tensorAxip
  val uramAxip = p(XbarParamsKey).uramAxip
  val maxHartIdBits = p(MaxHartIdBits)

  @public val io = IO(new Bundle {
    val hartId = Input(UInt(maxHartIdBits.W))
    val resourceClear = Input(UInt(32.W))
    val s_axi_tensor = Flipped(new ExtAxiBundle(uramAxip))
    val m_axi_tensor = new ExtAxiBundle(tensorAxip)
    val m_axi_scalar = new ExtAxiBundle(scalarAxip)
    val scalar_int_in = Input(
      new Bundle {
        val mtip = Bool()
        val msip = Bool()
        val meip = Bool()
        val debug = Bool()
      }
    )
    val perf = Output(new RVTPerfEvent)
    val scalarCommit = Output(UInt(2.W))
    val tensor_int_out = Output(new Bool())
    val time = Input(ValidIO(UInt(64.W)))
  })
}

class NpuCore(implicit p: Parameters) extends BaseNpuCore {

  val scalarCore = Module(
    if (p(WiredrvParamsKey).isDefined) (new WiredrvCore)
    else (new blackbox.ScalarCore)
  )
  val tensorCore = if (p(RvtngParamsKey).isDefined) {
    withReset(reset.asAsyncReset) { Module(new RvtngCore) }
  } else {
    Module(new blackbox.RvtngCore)
  }

  scalarCore.io.hartId := io.hartId
  io.m_axi_scalar <> scalarCore.io.m_axi
  scalarCore.io.mtip := io.scalar_int_in.mtip
  scalarCore.io.msip := io.scalar_int_in.msip
  scalarCore.io.meip := io.scalar_int_in.meip || tensorCore.io.interrupt
  scalarCore.io.debug := io.scalar_int_in.debug
  scalarCore.io.time := io.time

  tensorCore.io.hartId := io.hartId
  tensorCore.io.instReq <> scalarCore.io.tensorInst
  scalarCore.io.tensorResp <> tensorCore.io.instResp

  tensorCore.io.s_axi <> io.s_axi_tensor
  io.m_axi_tensor <> tensorCore.io.m_axi
  val resources = Module(new ResourceGlobalMgr(1))
  resources.io.clients.head <> tensorCore.io.sharedResource
  resources.io.clear := io.resourceClear
  io.tensor_int_out := tensorCore.io.interrupt
  io.perf := tensorCore.io.perf
  io.scalarCommit := scalarCore.io.scalarCommit

}
