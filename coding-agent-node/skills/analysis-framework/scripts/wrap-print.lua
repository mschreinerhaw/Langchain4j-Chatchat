-- Add print-only break opportunities to long identifiers and labels.
function Str(node)
  node.text = node.text:gsub("[A-Za-z0-9_/:%-%.]+", function(word)
    if #word <= 28 then return word end
    local parts = {}
    for start = 1, #word, 20 do parts[#parts + 1] = word:sub(start, start + 19) end
    return table.concat(parts, utf8.char(0x200B))
  end)
  return node
end
