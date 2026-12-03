(module
  (func (export "run") (param i32 i64) (result i64) (local i64)
    (local.set 2 (i64.xor (local.get 1) (i64.const 77)))
    block
#foreach ($arm in $arms)
    block
#end
    local.get 0
    br_table #foreach ($target in $targets)$target #end$default
#foreach ($arm in $arms)
    end
    (return (i64.xor (i64.add (local.get 2) (i64.const $arm)) (i64.const 2731)))
#end
    end
    (i64.add (local.get 2) (i64.const 9999)))
)
