package main

import (
	"fmt"
	"io"
	"net/http"
	"os"

	"github.com/monkeyWie/goed2k/protocol/server"
)

func main() {
	url := os.Args[1]
	resp, err := http.Get(url)
	if err != nil {
		fmt.Println("ERR get:", err)
		os.Exit(1)
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(resp.Body)
	fmt.Println("http:", resp.StatusCode, "bytes:", len(data))
	met, err := server.ParseServerMet(data)
	if err != nil {
		fmt.Println("ERR parse:", err)
		os.Exit(2)
	}
	fmt.Println("servers:", len(met.Servers))
	for _, s := range met.Servers {
		fmt.Println(s.Endpoint.String())
	}
}

