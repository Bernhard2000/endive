;; Cross-instance indirect tail-call peer B: shares a funcref table and tag with peer A.
(module
  (type $tag_i (func (param i32)))
  (type $ii_i (func (param i32 i32) (result i32)))
  (type $ir_r (func (param i32 externref) (result externref)))
  (type $r_i (func (param externref) (result i32)))
  (type $i_i (func (param i32) (result i32)))
  (type $v_v (func))

  (import "env" "table" (table $t 8 funcref))
  (import "env" "err" (tag $err (type $tag_i)))

  (elem (i32.const 1) $pong)
  (elem (i32.const 3) $pong_ref)
  (elem (i32.const 4) $is_null_ref)
  (elem (i32.const 5) $throw_err)
  (elem (i32.const 7) $loop_b)

  (func $pong (type $ii_i) (param $n i32) (param $acc i32) (result i32)
    (if (i32.eqz (local.get $n))
      (then (return (local.get $acc))))
    (return_call_indirect $t (type $ii_i)
      (i32.sub (local.get $n) (i32.const 1))
      (i32.add (local.get $acc) (i32.const 2))
      (i32.const 0)))

  (func $pong_ref (type $ir_r) (param $n i32) (param $r externref) (result externref)
    (if (i32.eqz (local.get $n))
      (then (return (local.get $r))))
    (return_call_indirect $t (type $ir_r)
      (i32.sub (local.get $n) (i32.const 1))
      (local.get $r)
      (i32.const 2)))

  (func $is_null_ref (type $r_i) (param $r externref) (result i32)
    (ref.is_null (local.get $r)))

  (func $throw_err (type $i_i) (param $v i32) (result i32)
    (throw $err (local.get $v)))

  (func $loop_b (type $v_v)
    (return_call_indirect $t (type $v_v) (i32.const 6))))
